import Foundation
import MC1FFIBindings
@testable import MC1Services
import ObjectiveC
import Synchronization

final class TestMeshLink: RustMeshLink, Sendable {
  enum HandshakeBehavior: Sendable {
    case normal
    case stall
    case dropOnFirstWrite(AppleRustEngineBridge.LinkDropReason)
  }

  enum LoginBehavior: Sendable {
    case succeed(isAdmin: Bool = true, permissions: UInt8 = 3, firmwareLevel: UInt8 = 1)
    case stallAfterSentAck(suggestedTimeoutMs: UInt32 = 5000)
    case fail
  }

  static let publicKeyLength = 32
  static let prefixLength = 6
  static let defaultFirmwareVersion: UInt8 = 10
  static let defaultMaxContacts: UInt16 = 100
  static let defaultMaxChannels: UInt8 = 4
  static let defaultUnixSeconds: UInt32 = 1_700_000_000
  static let defaultBatteryMillivolts: UInt16 = 4050
  static let defaultBlePin: UInt32 = 123_456
  static let defaultFrequencyKhz: UInt32 = 915_000
  static let defaultBandwidthHz: UInt32 = 250_000
  static let defaultSpreadingFactor: UInt8 = 10
  static let defaultCodingRate: UInt8 = 5
  static let defaultTxPower: UInt8 = 20
  static let defaultMaxTxPower: UInt8 = 22

  static let cmdAppStart: UInt8 = 0x01
  static let cmdGetContacts: UInt8 = 0x04
  static let cmdGetTime: UInt8 = 0x05
  static let cmdSetTime: UInt8 = 0x06
  static let cmdGetMessage: UInt8 = 0x0A
  static let cmdGetBattery: UInt8 = 0x14
  static let cmdDeviceQuery: UInt8 = 0x16
  static let cmdExportPrivateKey: UInt8 = 0x17
  static let cmdSendLogin: UInt8 = 0x1A
  static let cmdGetChannel: UInt8 = 0x1F
  static let cmdSendControlData: UInt8 = 0x37
  static let cmdGetAutoAddConfig: UInt8 = 0x3B

  static let respOk: UInt8 = 0x00
  static let respErr: UInt8 = 0x01
  static let respContactsStart: UInt8 = 0x02
  static let respEndOfContacts: UInt8 = 0x04
  static let respSelfInfo: UInt8 = 0x05
  static let respSent: UInt8 = 0x06
  static let respCurrTime: UInt8 = 0x09
  static let respNoMoreMessages: UInt8 = 0x0A
  static let respBattery: UInt8 = 0x0C
  static let respDeviceInfo: UInt8 = 0x0D
  static let respDisabled: UInt8 = 0x0F
  static let respChannelInfo: UInt8 = 0x12
  static let respAutoAddConfig: UInt8 = 0x19
  static let pushLoginSuccess: UInt8 = 0x85
  static let pushLoginFail: UInt8 = 0x86
  static let errNotFound: UInt8 = 0x02

  static let publicChannelSecret = Data([
    0x8B, 0x33, 0x87, 0xE9, 0xC5, 0xCD, 0xEA, 0x6A,
    0xC9, 0xE5, 0xED, 0xBA, 0xA1, 0x15, 0xCD, 0x72
  ])

  private struct SentWaiter: Sendable {
    let id: UUID
    let predicate: @Sendable (Data) -> Bool
    let continuation: CheckedContinuation<Data, Error>
  }

  private struct State: Sendable {
    var listener: RustMeshLinkListener?
    var connected = false
    var connectCount = 0
    var disconnectCount = 0
    var sentFrames: [Data] = []
    var sentWaiters: [SentWaiter] = []
    var handshakeBehavior: HandshakeBehavior
    var loginBehavior: LoginBehavior = .succeed()
    var maxWriteLength: Int?
    var nextTag: UInt32 = 0x0100
    var commandInterceptor: (@Sendable (UInt8, Data) async -> [Data]?)?
  }

  let publicKey: Data
  let nodeName: String
  let firmwareVersion: UInt8
  let maxContacts: UInt16
  let maxChannels: UInt8
  let unixSeconds: UInt32
  let batteryMillivolts: UInt16
  let channels: [UInt8: (name: String, secret: Data)]
  private let inboundQueue = DispatchQueue(label: "com.mc1.test.mesh-link")
  private let state: Mutex<State>

  init(
    publicKey: Data = Data(repeating: 0x01, count: TestMeshLink.publicKeyLength),
    nodeName: String = "TestRadio",
    firmwareVersion: UInt8 = TestMeshLink.defaultFirmwareVersion,
    maxContacts: UInt16 = TestMeshLink.defaultMaxContacts,
    maxChannels: UInt8 = TestMeshLink.defaultMaxChannels,
    unixSeconds: UInt32 = TestMeshLink.defaultUnixSeconds,
    batteryMillivolts: UInt16 = TestMeshLink.defaultBatteryMillivolts,
    channels: [UInt8: (name: String, secret: Data)] = [0: ("Public", TestMeshLink.publicChannelSecret)],
    handshakeBehavior: HandshakeBehavior = .normal
  ) {
    self.publicKey = publicKey
    self.nodeName = nodeName
    self.firmwareVersion = firmwareVersion
    self.maxContacts = maxContacts
    self.maxChannels = maxChannels
    self.unixSeconds = unixSeconds
    self.batteryMillivolts = batteryMillivolts
    self.channels = channels
    state = Mutex(State(handshakeBehavior: handshakeBehavior))
  }

  var isConnected: Bool {
    get async {
      state.withLock { $0.connected }
    }
  }

  var sentFrames: [Data] {
    state.withLock { $0.sentFrames }
  }

  var connectCount: Int {
    state.withLock { $0.connectCount }
  }

  var disconnectCount: Int {
    state.withLock { $0.disconnectCount }
  }

  func setLoginBehavior(_ behavior: LoginBehavior) {
    state.withLock { $0.loginBehavior = behavior }
  }

  func setMaximumWriteLength(_ maxBytes: Int?) {
    state.withLock { $0.maxWriteLength = maxBytes }
  }

  func setCommandInterceptor(_ interceptor: (@Sendable (UInt8, Data) async -> [Data]?)?) {
    state.withLock { $0.commandInterceptor = interceptor }
  }

  func setListener(_ listener: RustMeshLinkListener?) {
    state.withLock { $0.listener = listener }
  }

  func connect() async throws {
    state.withLock { current in
      current.connectCount += 1
      current.connected = true
    }
  }

  func disconnect() async {
    state.withLock { current in
      if current.connected {
        current.connected = false
        current.disconnectCount += 1
      }
    }
  }

  func pushInboundFrame(_ frame: Data) {
    enqueueInbound([frame])
  }

  func drop(reason: AppleRustEngineBridge.LinkDropReason = .connectionLost) {
    let listener = state.withLock { current -> RustMeshLinkListener? in
      current.connected = false
      return current.listener
    }
    listener?.onDisconnected(reason)
  }

  func waitForSentFrame(matching predicate: @escaping @Sendable (Data) -> Bool) async throws -> Data {
    let waiterID = UUID()
    return try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { continuation in
        let existing = state.withLock { current -> Data? in
          if let match = current.sentFrames.first(where: predicate) {
            return match
          }
          current.sentWaiters.append(
            SentWaiter(id: waiterID, predicate: predicate, continuation: continuation)
          )
          return nil
        }
        if let existing {
          continuation.resume(returning: existing)
        }
      }
    } onCancel: {
      let cancelled = state.withLock { current -> CheckedContinuation<Data, Error>? in
        guard let index = current.sentWaiters.firstIndex(where: { $0.id == waiterID }) else { return nil }
        return current.sentWaiters.remove(at: index).continuation
      }
      cancelled?.resume(throwing: CancellationError())
    }
  }

  func writeFrame(_ bytes: Data) async -> WriteOutcome {
    if let limit = state.withLock({ $0.maxWriteLength }), bytes.count > limit {
      return .linkRejectedBeforeSubmit
    }
    guard state.withLock({ $0.connected }) else {
      return .linkRejectedBeforeSubmit
    }

    let (behavior, interceptor) = state.withLock { current -> (HandshakeBehavior, (@Sendable (UInt8, Data) async -> [Data]?)?) in
      current.sentFrames.append(bytes)
      var remaining: [SentWaiter] = []
      var matched: [CheckedContinuation<Data, Error>] = []
      for waiter in current.sentWaiters {
        if waiter.predicate(bytes) {
          matched.append(waiter.continuation)
        } else {
          remaining.append(waiter)
        }
      }
      current.sentWaiters = remaining
      for continuation in matched {
        continuation.resume(returning: bytes)
      }
      return (current.handshakeBehavior, current.commandInterceptor)
    }

    switch behavior {
    case .stall:
      return .acked
    case let .dropOnFirstWrite(reason):
      inboundQueue.async { [self] in
        drop(reason: reason)
      }
      return .acked
    case .normal:
      break
    }

    guard let command = bytes.first else {
      return .acked
    }
    if let interceptor, let customReplies = await interceptor(command, bytes) {
      enqueueInbound(customReplies)
      return .acked
    }
    let replies = buildDefaultReplies(for: command, frame: bytes)
    enqueueInbound(replies)
    return .acked
  }

  func buildDefaultReplies(for command: UInt8, frame: Data) -> [Data] {
    switch command {
    case Self.cmdAppStart:
      return [Self.selfInfoFrame(publicKey: publicKey, name: nodeName)]

    case Self.cmdDeviceQuery:
      return [
        Self.deviceInfoFrame(
          firmwareVersion: firmwareVersion,
          maxContacts: maxContacts,
          maxChannels: maxChannels
        )
      ]

    case Self.cmdGetTime:
      return [Data([Self.respCurrTime]) + Self.littleEndianBytes(unixSeconds)]

    case Self.cmdSetTime, Self.cmdSendControlData:
      return [Data([Self.respOk])]

    case Self.cmdGetAutoAddConfig:
      return [Data([Self.respAutoAddConfig, 0x00, 0x00])]

    case Self.cmdExportPrivateKey:
      return [Data([Self.respDisabled])]

    case Self.cmdGetContacts:
      return [
        Data([Self.respContactsStart]) + Self.littleEndianBytes(UInt32(0)),
        Data([Self.respEndOfContacts]) + Self.littleEndianBytes(unixSeconds)
      ]

    case Self.cmdGetChannel:
      let slot = frame.count > 1 ? frame[1] : 0
      guard slot < maxChannels else {
        return [Data([Self.respErr, Self.errNotFound])]
      }
      let entry = channels[slot] ?? ("", Data(repeating: 0, count: 16))
      return [Self.channelInfoFrame(index: slot, name: entry.name, secret: entry.secret)]

    case Self.cmdGetMessage:
      return [Data([Self.respNoMoreMessages])]

    case Self.cmdGetBattery:
      return [Data([Self.respBattery]) + Self.littleEndianBytes(batteryMillivolts)]

    case Self.cmdSendLogin:
      return buildLoginReplies(for: frame)

    default:
      return [Data([Self.respOk])]
    }
  }

  private func buildLoginReplies(for frame: Data) -> [Data] {
    let destPrefix = if frame.count >= 1 + Self.prefixLength {
      Data(frame[1..<(1 + Self.prefixLength)])
    } else {
      Data(repeating: 0, count: Self.prefixLength)
    }
    let (tag, behavior) = state.withLock { current -> (Data, LoginBehavior) in
      current.nextTag &+= 1
      return (Self.littleEndianBytes(current.nextTag), current.loginBehavior)
    }
    switch behavior {
    case let .stallAfterSentAck(timeoutMs):
      return [Self.sentFrame(tag: tag, suggestedTimeoutMs: timeoutMs)]
    case let .succeed(isAdmin, permissions, firmwareLevel):
      let sent = Self.sentFrame(tag: tag, suggestedTimeoutMs: 1000)
      let push = Data([Self.pushLoginSuccess, isAdmin ? 0x01 : 0x00]) +
        destPrefix +
        Self.littleEndianBytes(unixSeconds) +
        Data([permissions, firmwareLevel])
      return [sent, push]
    case .fail:
      let sent = Self.sentFrame(tag: tag, suggestedTimeoutMs: 1000)
      let push = Data([Self.pushLoginFail, 0x00]) + destPrefix
      return [sent, push]
    }
  }

  private func enqueueInbound(_ frames: [Data]) {
    guard !frames.isEmpty else { return }
    inboundQueue.async { [self] in
      let listener = state.withLock { current -> RustMeshLinkListener? in
        current.connected ? current.listener : nil
      }
      guard let listener else { return }
      for frame in frames {
        listener.onReceived(frame)
      }
    }
  }

  static func littleEndianBytes(_ value: some FixedWidthInteger) -> Data {
    var little = value.littleEndian
    return withUnsafeBytes(of: &little) { Data($0) }
  }

  static func paddedUTF8(_ text: String, length: Int) -> Data {
    let prefix = Data(text.utf8).prefix(length)
    return prefix + Data(repeating: 0, count: length - prefix.count)
  }

  static func sentFrame(tag: Data, suggestedTimeoutMs: UInt32) -> Data {
    Data([respSent, 0x00]) + tag.prefix(4) + littleEndianBytes(suggestedTimeoutMs)
  }

  static func selfInfoFrame(publicKey: Data, name: String) -> Data {
    Data([respSelfInfo, 0x01, defaultTxPower, defaultMaxTxPower]) +
      publicKey.prefix(publicKeyLength) +
      Data(repeating: 0, count: 12) +
      littleEndianBytes(defaultFrequencyKhz) +
      littleEndianBytes(defaultBandwidthHz) +
      Data([defaultSpreadingFactor, defaultCodingRate]) +
      Data(name.utf8)
  }

  static func deviceInfoFrame(
    firmwareVersion: UInt8 = defaultFirmwareVersion,
    maxContacts: UInt16 = defaultMaxContacts,
    maxChannels: UInt8 = defaultMaxChannels,
    blePin: UInt32 = defaultBlePin,
    manufacturerName: String = "SwiftTestRadio",
    firmwareVersionString: String = "1.11.0",
    includeExtendedFields: Bool = false
  ) -> Data {
    let contactsHalf = UInt8(clamping: maxContacts / 2)
    var frame = Data([respDeviceInfo, firmwareVersion, contactsHalf, maxChannels]) +
      littleEndianBytes(blePin) +
      paddedUTF8("2026-01-01", length: 12) +
      paddedUTF8(manufacturerName, length: 40) +
      paddedUTF8(firmwareVersionString, length: 20)
    if includeExtendedFields {
      frame.append(contentsOf: [0, 0])
    }
    return frame
  }

  static func contactFrame(
    publicKey: Data,
    name: String,
    typeRawValue: UInt8 = MC1Services.ContactType.chat.rawValue,
    flags: UInt8 = 0,
    outPathLength: UInt8 = ProtocolLimits.floodPathSentinel,
    outPath: Data = Data(),
    lastAdvertTimestamp: UInt32 = defaultUnixSeconds,
    lastModified: UInt32 = defaultUnixSeconds
  ) -> Data {
    var frame = Data([ResponseCode.contact.rawValue])
    let keyPrefix = publicKey.prefix(publicKeyLength)
    frame.append(keyPrefix + Data(repeating: 0, count: publicKeyLength - keyPrefix.count))
    frame.append(typeRawValue)
    frame.append(flags)
    frame.append(outPathLength)
    let pathPrefix = outPath.prefix(ProtocolLimits.maxPathSize)
    frame.append(pathPrefix + Data(repeating: 0, count: ProtocolLimits.maxPathSize - pathPrefix.count))
    frame.append(paddedUTF8(name, length: ProtocolLimits.maxNameLength))
    frame.append(littleEndianBytes(lastAdvertTimestamp))
    frame.append(littleEndianBytes(Int32(0)))
    frame.append(littleEndianBytes(Int32(0)))
    frame.append(littleEndianBytes(lastModified))
    return frame
  }

  static func channelInfoFrame(index: UInt8, name: String, secret: Data) -> Data {
    Data([respChannelInfo, index]) + paddedUTF8(name, length: 32) + secret.prefix(16)
  }
}

final class TestRustRuntime: Sendable {
  struct SeedDevice: Encodable, Sendable {
    var id: UUID
    var radioID: UUID
    var publicKey: Data
    var nodeName: String
    var firmwareVersion: UInt8 = 10
    var firmwareVersionString: String = "1.11.0"
    var manufacturerName: String = "MC1Test"
    var buildDate: String = "2026-01-01"
    var maxContacts: UInt16 = 100
    var maxChannels: UInt8 = 4
    var frequency: UInt32 = 915_000
    var bandwidth: UInt32 = 250_000
    var spreadingFactor: UInt8 = 10
    var codingRate: UInt8 = 5
    var txPower: Int8 = 20
    var maxTxPower: Int8 = 22
    var latitude: Double = 0
    var longitude: Double = 0
    var blePin: UInt32 = 123_456
    var clientRepeat = false
    var pathHashMode: UInt8 = 0
    var manualAddContacts = false
    var autoAddConfig: UInt8 = 0
    var autoAddMaxHops: UInt8 = 0
    var multiAcks: UInt8 = 2
    var telemetryModeBase: UInt8 = 2
    var telemetryModeLoc: UInt8 = 0
    var telemetryModeEnv: UInt8 = 0
    var advertLocationPolicy: UInt8 = 0
    var lastConnected: Double = 1_700_000_000
    var lastContactSync: UInt32 = 0
    var isActive = true
    var knownRegions: [String] = []

    init(
      id: UUID = UUID(),
      radioID: UUID = UUID(),
      publicKey: Data = Data(repeating: 0xAA, count: TestMeshLink.publicKeyLength),
      nodeName: String = "SeededNode",
      isActive: Bool = true
    ) {
      self.id = id
      self.radioID = radioID
      self.publicKey = publicKey
      self.nodeName = nodeName
      self.isActive = isActive
    }
  }

  struct SeedContact: Encodable, Sendable {
    var id: UUID
    var radioID: UUID
    var publicKey: Data
    var name: String
    var typeRawValue: UInt8 = 1
    var flags: UInt8 = 0
    var outPathLength: UInt8 = 0xFF
    var outPath = Data()
    var lastAdvertTimestamp: UInt32 = 1_700_000_000
    var latitude: Double = 0
    var longitude: Double = 0
    var lastModified: UInt32 = 1_700_000_000
    var isBlocked = false
    var isFavorite = false
    var isMuted = false
    var isMyNode = false
    var isPinned = false
    var unreadCount: Int64 = 0
    var unreadMentionCount: Int64 = 0

    init(
      id: UUID = UUID(),
      radioID: UUID,
      publicKey: Data = Data(repeating: 0xBB, count: TestMeshLink.publicKeyLength),
      name: String = "Alice",
      typeRawValue: UInt8 = 1
    ) {
      self.id = id
      self.radioID = radioID
      self.publicKey = publicKey
      self.name = name
      self.typeRawValue = typeRawValue
    }
  }

  struct SeedChannel: Encodable, Sendable {
    var id: UUID
    var radioID: UUID
    var index: UInt8
    var name: String
    var secret: Data
    var isEnabled = true
    var isPinned = false
    var notificationLevel: UInt8 = 2
    var unreadCount: Int64 = 0
    var unreadMentionCount: Int64 = 0
    var floodScopeModeRawValue = "inherit"

    init(
      id: UUID = UUID(),
      radioID: UUID,
      index: UInt8 = 0,
      name: String = "Public",
      secret: Data = TestMeshLink.publicChannelSecret
    ) {
      self.id = id
      self.radioID = radioID
      self.index = index
      self.name = name
      self.secret = secret
    }
  }

  private struct BackupManifestFixture: Encodable {
    let blockedChannelSenderCount: UInt64 = 0
    let channelCount: UInt64
    let contactCount: UInt64
    let deviceCount: UInt64
    let discoveredNodeCount: UInt64 = 0
    let messageCount: UInt64 = 0
    let messageRepeatCount: UInt64 = 0
    let nodeStatusSnapshotCount: UInt64 = 0
    let reactionCount: UInt64 = 0
    let remoteNodeSessionCount: UInt64 = 0
    let roomMessageCount: UInt64 = 0
    let savedTracePathCount: UInt64 = 0
  }

  private struct BackupEnvelopeFixture: Encodable {
    let version = 2
    let exportDate: Double
    let appVersion: String
    let appBuild: String
    let manifest: BackupManifestFixture
    let devices: [SeedDevice]
    let contacts: [SeedContact]
    let channels: [SeedChannel]
    let messages: [String] = []
    let messageRepeats: [String] = []
    let reactions: [String] = []
    let roomMessages: [String] = []
    let remoteNodeSessions: [String] = []
    let savedTracePaths: [String] = []
    let blockedChannelSenders: [String] = []
    let nodeStatusSnapshots: [String] = []
    let discoveredNodes: [String] = []
  }

  private final class RemovedPairingsRecorder: Sendable {
    private let entries = Mutex<[(radioID: UUID, bluetoothPeripheralID: UUID?)]>([])

    func append(radioID: UUID, bluetoothPeripheralID: UUID?) {
      entries.withLock { $0.append((radioID, bluetoothPeripheralID)) }
    }

    func snapshot() -> [(radioID: UUID, bluetoothPeripheralID: UUID?)] {
      entries.withLock { $0 }
    }
  }

  let rootDirectory: URL
  let clock: TestRustClock
  let keychainStore: TestKeychainStore
  let host: RustRuntimeHost
  let bridge: AppleRustEngineBridge
  private let removedPairingsRecorder = RemovedPairingsRecorder()
  private let shutdownOnce = Mutex(false)

  init(
    rootDirectory: URL? = nil,
    isProtectedDataAvailable: Bool = true,
    clock: TestRustClock = TestRustClock(),
    keychainStore: TestKeychainStore = TestKeychainStore(),
    onRemovePairingDisposition: AppleRustEngineBridge.PairingRemovalDisposition = .removed
  ) throws {
    let resolvedRoot = rootDirectory ?? FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-rust-test-\(UUID().uuidString)", isDirectory: true)
    self.rootDirectory = resolvedRoot
    self.clock = clock
    self.keychainStore = keychainStore
    host = try RustRuntimeHost.open(
      rootDirectory: resolvedRoot,
      isProtectedDataAvailable: isProtectedDataAvailable,
      clock: clock,
      keychainClient: keychainStore.makeClient()
    )
    let recorder = removedPairingsRecorder
    bridge = AppleRustEngineBridge(
      host: host,
      clock: clock,
      onRemovePairing: { radioID, bluetoothPeripheralID in
        recorder.append(radioID: radioID, bluetoothPeripheralID: bluetoothPeripheralID)
        return onRemovePairingDisposition
      }
    )
  }

  deinit {
    shutdown()
  }

  var removedPairings: [(radioID: UUID, bluetoothPeripheralID: UUID?)] {
    removedPairingsRecorder.snapshot()
  }

  @discardableResult
  func seedBackup(
    devices: [SeedDevice] = [],
    contacts: [SeedContact] = [],
    channels: [SeedChannel] = [],
    exportDate: Double = 1_700_000_000,
    appVersion: String = "1.9.0",
    appBuild: String = "1"
  ) async throws -> FfiImportResult {
    let envelope = BackupEnvelopeFixture(
      exportDate: exportDate,
      appVersion: appVersion,
      appBuild: appBuild,
      manifest: BackupManifestFixture(
        channelCount: UInt64(channels.count),
        contactCount: UInt64(contacts.count),
        deviceCount: UInt64(devices.count)
      ),
      devices: devices,
      contacts: contacts,
      channels: channels
    )
    let encoder = JSONEncoder()
    encoder.outputFormatting = .sortedKeys
    let jsonData = try encoder.encode(envelope)
    return try await stageAndCommitBackupJSON(jsonData)
  }

  @discardableResult
  func stageAndCommitBackupJSON(
    _ rawJSONData: Data,
    nowUnix: UInt32 = 1_700_000_100
  ) async throws -> FfiImportResult {
    let compressed = try (rawJSONData as NSData).compressed(using: .zlib) as Data
    let archiveURL = rootDirectory.appendingPathComponent("seed-\(UUID().uuidString).mc1backup")
    try compressed.write(to: archiveURL, options: .atomic)
    defer { try? FileManager.default.removeItem(at: archiveURL) }

    return try await host.runCancellableBackup { runtime, cancel in
      let staged = try runtime.stageBackupFromPath(path: archiveURL.path, cancel: cancel)
      return try runtime.commitStagedBackup(
        staged: staged,
        nowUnix: nowUnix,
        localUserDefaults: nil,
        cancel: cancel
      )
    }
  }

  @discardableResult
  func connectLink(
    _ link: TestMeshLink,
    transportID: UUID = UUID(),
    endpoint: ConnectionMethod? = nil
  ) async throws -> (generation: UInt64, radioID: UUID) {
    let resolvedEndpoint = endpoint ?? .bluetooth(peripheralUUID: transportID, displayName: link.nodeName)
    let states = host.connectionStates()
    let generation = try await bridge.attachLink(
      link,
      endpoint: resolvedEndpoint
    )
    for await state in states {
      if case let .ready(readyGen, radioId, _, _, _) = state,
         readyGen == generation {
        return (generation, radioId.uuid)
      }
    }
    throw CancellationError()
  }

  func shutdown(removeDirectory: Bool = true) {
    let shouldRun = shutdownOnce.withLock { ran -> Bool in
      guard !ran else { return false }
      ran = true
      return true
    }
    guard shouldRun else { return }
    bridge.close()
    host.shutdown()
    if removeDirectory {
      try? FileManager.default.removeItem(at: rootDirectory)
    }
  }
}

private final class TestTempDirectoryGuard {
  let rootDirectory: URL
  let removeOnDeinit: Bool

  init(rootDirectory: URL, removeOnDeinit: Bool) {
    self.rootDirectory = rootDirectory
    self.removeOnDeinit = removeOnDeinit
  }

  deinit {
    if removeOnDeinit {
      try? FileManager.default.removeItem(at: rootDirectory)
    }
  }
}

private final class TestHostShutdownGuard {
  let host: RustRuntimeHost

  init(host: RustRuntimeHost) {
    self.host = host
  }

  deinit {
    host.shutdown()
  }
}

private nonisolated(unsafe) var tempDirectoryGuardKey: UInt8 = 0
private nonisolated(unsafe) var hostShutdownGuardKey: UInt8 = 0

public final class TestRustContainer: Sendable {
  public let rootDirectory: URL
  public let host: RustRuntimeHost
  public let clock: any RustBridgeClock
  public let keychainStore: TestKeychainStore
  private let removeDirectoryOnShutdown: Bool
  private let shutdownOnce = Mutex(false)

  public init(
    rootDirectory: URL? = nil,
    ownsDirectory: Bool? = nil,
    isProtectedDataAvailable: Bool = true,
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    keychainStore: TestKeychainStore = TestKeychainStore()
  ) throws {
    let shouldOwnDirectory = ownsDirectory ?? (rootDirectory == nil)
    let resolvedRoot = rootDirectory ?? FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-test-rust-\(UUID().uuidString)", isDirectory: true)
    self.rootDirectory = resolvedRoot
    self.clock = clock
    self.keychainStore = keychainStore
    removeDirectoryOnShutdown = shouldOwnDirectory
    let openedHost = try RustRuntimeHost.open(
      rootDirectory: resolvedRoot,
      isProtectedDataAvailable: isProtectedDataAvailable,
      clock: clock,
      keychainClient: keychainStore.makeClient()
    )
    host = openedHost
    let guardObject = TestTempDirectoryGuard(
      rootDirectory: resolvedRoot,
      removeOnDeinit: shouldOwnDirectory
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

  public func shutdown(removeDirectory: Bool? = nil) {
    let shouldRun = shutdownOnce.withLock { ran -> Bool in
      guard !ran else { return false }
      ran = true
      return true
    }
    guard shouldRun else { return }
    host.shutdown()
    if removeDirectory ?? removeDirectoryOnShutdown {
      try? FileManager.default.removeItem(at: rootDirectory)
    }
  }

  public func connectTestRadio(
    _ transport: any iOSMeshTransport,
    deviceID: UUID = UUID()
  ) async throws -> (bridge: AppleRustEngineBridge, radioID: UUID) {
    let bridge = AppleRustEngineBridge(host: host)
    let phaseStream = host.connectionPhaseUpdates()
    let generation = try await bridge.attachBLE(transport: transport, deviceID: deviceID)
    for await phase in phaseStream {
      if case let .ready(readyGen, radioID, _, _, _) = phase, readyGen == generation {
        return (bridge, radioID)
      }
    }
    throw CancellationError()
  }
}

public extension RustDataStore {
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
public extension ConnectionManager {
  convenience init(
    modelContainer: TestRustContainer,
    defaults: UserDefaults = .standard,
    stateMachine: (any BLEStateMachineProtocol)? = nil,
    transport: (any iOSMeshTransport)? = nil,
    pairing: (any DevicePairingService)? = nil,
    reconnectionClock: (any Clock<Duration>)? = nil,
    wifiReconnectCooldown: TimeInterval = ConnectionManager.wifiReconnectCooldown,
    notificationSystemOperations: NotificationService.SystemOperations? = nil,
    makeWiFiTransport: @escaping @Sendable () -> any WiFiMeshTransport = { WiFiTransport() }
  ) {
    self.init(
      host: modelContainer.host,
      defaults: defaults,
      stateMachine: stateMachine,
      transport: transport,
      pairing: pairing,
      reconnectionClock: reconnectionClock,
      wifiReconnectCooldown: wifiReconnectCooldown,
      notificationSystemOperations: notificationSystemOperations,
      makeWiFiTransport: makeWiFiTransport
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
public extension ServiceContainer {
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

@MainActor
public extension ChatCoordinator {
  static func makeTestFixture(
    conversationID: ChatConversationID = .dm(radioID: UUID(), contactID: UUID())
  ) -> ChatCoordinator {
    // swiftlint:disable:next force_try
    let container = try! TestRustContainer()
    let store = RustDataStore(host: container.host)
    let coordinator = ChatCoordinator(conversationID: conversationID, dataStore: store)
    let cleanup = TestHostShutdownGuard(host: container.host)
    objc_setAssociatedObject(coordinator, &hostShutdownGuardKey, cleanup, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
    return coordinator
  }

  func seedMessages(_ newMessages: [MessageDTO]) {
    replaceAll(newMessages)
  }

  func markLoadedFixture() {
    markLoaded()
  }
}

public extension DeviceDTO {
  static func testFixture(
    radioID: UUID = UUID(),
    publicKey: Data = Data(repeating: 0x01, count: ProtocolLimits.publicKeySize),
    nodeName: String = "Test Radio",
    firmwareVersion: UInt8 = 14,
    maxChannels: UInt8 = 8,
    latitude: Double = 0,
    longitude: Double = 0,
    advertLocationPolicy: UInt8 = 0,
    pathHashMode: UInt8 = 0,
    pairingState: MC1Services.PairingState = .paired,
    connectionMethods: [ConnectionMethod] = []
  ) -> DeviceDTO {
    DeviceDTO(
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
      pathHashMode: pathHashMode,
      manualAddContacts: false,
      multiAcks: 2,
      telemetryModeBase: 2,
      telemetryModeLoc: 0,
      telemetryModeEnv: 0,
      advertLocationPolicy: advertLocationPolicy,
      lastConnected: Date(),
      lastContactSync: 0,
      pairingState: pairingState,
      ocvPreset: nil,
      customOCVArrayString: nil,
      connectionMethods: connectionMethods
    )
  }
}

public extension ContactDTO {
  static func testFixture(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    publicKey: Data = Data(repeating: 0x01, count: ProtocolLimits.publicKeySize),
    name: String = "",
    nodeType: MC1Services.ContactNodeType = .chat,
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
    isVirtualLocalCli: Bool = false,
    myNodeFirmwareVersion: String? = nil
  ) -> ContactDTO {
    let resolvedFlags = isFavorite ? (flags | 0x01) : flags
    return ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: publicKey,
      name: name,
      nodeType: nodeType,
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
      isVirtualLocalCli: isVirtualLocalCli,
      myNodeFirmwareVersion: myNodeFirmwareVersion
    )
  }

  func with(nickname: String?) -> ContactDTO {
    ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: publicKey,
      name: name,
      nodeType: nodeType,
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
      isVirtualLocalCli: isVirtualLocalCli,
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
      nodeType: nodeType,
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
      isVirtualLocalCli: isVirtualLocalCli,
      myNodeFirmwareVersion: myNodeFirmwareVersion,
      hasAvatar: hasAvatar,
      avatarUpdatedAt: avatarUpdatedAt
    )
  }
}

public extension ChannelDTO {
  func with(unreadCount: Int) -> ChannelDTO {
    ChannelDTO(
      id: id,
      radioID: radioID,
      slotIndex: slotIndex,
      kind: kind,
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

public extension MessageDTO {
  static func testFixture(
    id: UUID = UUID(),
    admittedSeq: Int64 = 0,
    radioID: UUID = UUID(),
    contactID: UUID? = nil,
    channelID: UUID? = nil,
    text: String = "",
    timestamp: UInt32 = 0,
    createdAt: Date = Date(),
    sortDate: Date? = nil,
    direction: MessageDirection = .incoming,
    status: MC1Services.MessageStatus? = nil,
    textType: TextType = .plain,
    ackCode: UInt32? = nil,
    pathLength: UInt8 = 0,
    snr: Double? = nil,
    senderKeyPrefix: Data? = nil,
    senderNodeName: String? = nil,
    replyToID: UUID? = nil,
    roundTripTime: UInt32? = nil,
    heardRepeats: Int = 0,
    retryAttempt: Int = 0,
    maxRetryAttempts: Int = 0,
    reactionSummary: String? = nil,
    reactionTargetMessageID: UUID? = nil,
    reactionSenderName: String? = nil,
    payloadKind: MC1Services.MessagePayloadKind? = nil,
    mediaBlob: Data? = nil,
    hasInlineMedia: Bool? = nil,
    content: MC1Services.MessageContent? = nil
  ) -> MessageDTO {
    let resolvedStatus: MC1Services.MessageStatus = status ?? (
      direction == .incoming
        ? .received
        : (channelID != nil ? .channelOutgoing(.pending) : .dmOutgoing(.pending))
    )
    return MessageDTO(
      id: id,
      admittedSeq: admittedSeq,
      radioID: radioID,
      contactID: contactID,
      channelID: channelID,
      text: text,
      timestamp: timestamp,
      createdAt: createdAt,
      sortDate: sortDate,
      direction: direction,
      status: resolvedStatus,
      textType: textType,
      ackCode: ackCode,
      pathLength: pathLength,
      snr: snr,
      senderKeyPrefix: senderKeyPrefix,
      senderNodeName: senderNodeName,
      replyToID: replyToID,
      roundTripTime: roundTripTime,
      heardRepeats: heardRepeats,
      retryAttempt: retryAttempt,
      maxRetryAttempts: maxRetryAttempts,
      reactionSummary: reactionSummary,
      reactionTargetMessageID: reactionTargetMessageID,
      reactionSenderName: reactionSenderName,
      payloadKind: payloadKind,
      mediaBlob: mediaBlob,
      hasInlineMedia: hasInlineMedia,
      content: content
    )
  }
}
