import CryptoKit
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport

public final class MutableBox<T>: @unchecked Sendable {
  public var value: T

  public init(_ value: T) {
    self.value = value
  }
}

struct ParsedRxLogData: Sendable, Equatable {
  let snr: Double?
  let rssi: Int?
  let rawPayload: Data
  let routeType: RouteType
  let payloadType: PayloadType
  let payloadVersion: UInt8
  let payloadTypeBits: UInt8
  let transportCode: Data?
  let pathLength: UInt8
  let pathNodes: [UInt8]
  let packetPayload: Data
  let senderPubkeyPrefix: Data?
  let recipientPubkeyPrefix: Data?
  let packetHash: String

  init(
    snr: Double?,
    rssi: Int?,
    rawPayload: Data,
    routeType: RouteType,
    payloadType: PayloadType,
    payloadVersion: UInt8,
    payloadTypeBits: UInt8,
    transportCode: Data?,
    pathLength: UInt8,
    pathNodes: [UInt8],
    packetPayload: Data,
    senderPubkeyPrefix: Data? = nil,
    recipientPubkeyPrefix: Data? = nil
  ) {
    self.snr = snr
    self.rssi = rssi
    self.rawPayload = rawPayload
    self.routeType = routeType
    self.payloadType = payloadType
    self.payloadVersion = payloadVersion
    self.payloadTypeBits = payloadTypeBits
    self.transportCode = transportCode
    self.pathLength = pathLength
    self.pathNodes = pathNodes
    self.packetPayload = packetPayload
    self.senderPubkeyPrefix = senderPubkeyPrefix
    self.recipientPubkeyPrefix = recipientPubkeyPrefix
    packetHash = Self.computePacketHash(
      payloadTypeBits: payloadTypeBits,
      pathLength: pathLength,
      from: packetPayload
    )
  }

  static func computePacketHash(
    payloadTypeBits: UInt8 = 0,
    pathLength: UInt8 = 0,
    from packetPayload: Data
  ) -> String {
    let typeNibble = payloadTypeBits & 0x0F
    var hasher = SHA256()
    hasher.update(data: [typeNibble])
    if typeNibble == PayloadType.trace.rawValue {
      hasher.update(data: [pathLength, 0])
    }
    hasher.update(data: packetPayload)
    return hasher.finalize().prefix(8).map { String(format: "%02x", $0) }.joined()
  }
}

extension RxLogEntryDTO {
  init(
    id: UUID = UUID(),
    radioID: UUID,
    receivedAt: Date = Date(),
    from parsed: ParsedRxLogData,
    channelID: UUID? = nil,
    channelName: String? = nil,
    decryptStatus: DecryptStatus = .notApplicable,
    fromContactName: String? = nil,
    toContactName: String? = nil,
    senderTimestamp: UInt32? = nil,
    regionScope: String? = nil,
    regionScopeMatches: [String] = [],
    decodedText: String? = nil,
    datagramDataType: UInt16? = nil,
    datagramData: Data? = nil
  ) {
    self.init(
      id: id,
      radioID: radioID,
      receivedAt: receivedAt,
      snr: parsed.snr,
      rssi: parsed.rssi,
      routeType: parsed.routeType,
      payloadType: parsed.payloadType,
      payloadVersion: parsed.payloadVersion,
      transportCode: parsed.transportCode,
      pathLength: parsed.pathLength,
      pathNodes: Data(parsed.pathNodes),
      packetPayload: parsed.packetPayload,
      rawPayload: parsed.rawPayload,
      packetHash: parsed.packetHash,
      channelID: channelID,
      channelName: channelName,
      decryptStatus: decryptStatus,
      fromContactName: fromContactName,
      toContactName: toContactName,
      senderTimestamp: senderTimestamp,
      regionScope: regionScope,
      regionScopeMatches: regionScopeMatches,
      payloadTypeBits: parsed.payloadTypeBits,
      decodedText: decodedText,
      datagramDataType: datagramDataType,
      datagramData: datagramData
    )
  }
}

extension ReactionParser {
  static func parseDM(_ text: String) -> (emoji: String, messageHash: String)? {
    guard isReactionText(text, isDM: true) else { return nil }
    let lines = text.split(separator: "\n", omittingEmptySubsequences: false)
    guard lines.count == 2 else { return nil }
    return (String(lines[0]), String(lines[1]).lowercased())
  }

  static func buildReactionText(
    emoji: String,
    targetSender: String,
    targetText: String,
    targetTimestamp: UInt32
  ) -> String {
    let target = ChannelReactionTarget(
      senderName: targetSender,
      text: targetText,
      timestamp: targetTimestamp
    )
    return "@[\(target.senderName)]\(emoji)\n\(target.messageHash)"
  }

  static func buildDMReactionText(
    emoji: String,
    targetText: String,
    targetTimestamp: UInt32
  ) -> String {
    let target = ChannelReactionTarget(
      senderName: "",
      text: targetText,
      timestamp: targetTimestamp
    )
    return "\(emoji)\n\(target.messageHash)"
  }
}

@MainActor
extension ChatViewModel {
  @discardableResult
  func bindTestCoordinator(
    _ coordinator: ChatCoordinator,
    role: ChatWriterRole = .interactive
  ) -> Bool {
    timeline.bind(
      coordinator,
      dataStore: { [weak self] in self?.dataStore },
      senderTables: { [weak self] in self?.currentSenderTables() ?? .empty },
      postApply: { [weak self] in self?.decodeLegacyPreviewImages() },
      roleOverride: role
    )
  }
}

@MainActor
final class ConnectedAppTestHarness {
  let container: TestRustContainer
  let defaults: UserDefaults
  let suiteName: String
  let stateMachine: MockBLEStateMachine
  let radio: TestRadioTransport
  let pairing: MockAccessorySetupKitService
  let manager: ConnectionManager
  let appState: AppState
  let deviceID: UUID

  init(
    publicKey: Data = Data(repeating: 0x21, count: ProtocolLimits.publicKeySize),
    nodeName: String = "TestRadio",
    deviceID: UUID = UUID(),
    preSeededRadioID: UUID? = nil,
    notificationSystemOperations: NotificationService.SystemOperations? = nil,
    connectionUI: ConnectionUIState? = nil,
    conversationUnreadOperations: AppState.ConversationUnreadOperations = .live,
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    reconnectionClock: (any Clock<Duration>)? = nil
  ) async throws {
    suiteName = "test.connected-app.\(UUID().uuidString)"
    let defaults = UserDefaults(suiteName: suiteName)!
    defaults.removePersistentDomain(forName: suiteName)
    self.defaults = defaults
    container = try PersistenceStore.createContainer(inMemory: true, clock: clock)
    stateMachine = MockBLEStateMachine()
    radio = TestRadioTransport(publicKey: publicKey, maxChannels: 4, nodeName: nodeName)
    pairing = MockAccessorySetupKitService(requiresActiveSession: false)
    pairing.isSessionActive = false
    self.deviceID = deviceID
    manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: stateMachine,
      transport: radio,
      pairing: pairing,
      reconnectionClock: reconnectionClock,
      notificationSystemOperations: notificationSystemOperations
    )
    appState = AppState(
      modelContainer: container,
      isPlaceholder: true,
      defaults: defaults,
      injectedConnectionManager: manager,
      injectedConnectionUI: connectionUI,
      conversationUnreadOperations: conversationUnreadOperations
    )
    if let preSeededRadioID {
      try await manager.persistenceStore.saveDevice(
        DeviceDTO.testFixture(
          radioID: preSeededRadioID,
          publicKey: publicKey,
          nodeName: nodeName,
          connectionMethods: [.bluetooth(peripheralUUID: deviceID, displayName: nodeName)]
        )
      )
    }
  }

  @discardableResult
  func connect(forceReconnect: Bool = true) async throws -> ConnectionSnapshot {
    let result = try await manager.connect(to: deviceID, forceReconnect: forceReconnect)
    guard case let .operational(snapshot) = result else {
      throw ConnectionError.notConnected
    }
    return snapshot
  }

  func close() async {
    await radio.releaseAllGates()
    _ = await manager.disconnect(reason: .userInitiated)
    appState.shutdown()
    container.shutdown()
    defaults.removePersistentDomain(forName: suiteName)
  }
}
