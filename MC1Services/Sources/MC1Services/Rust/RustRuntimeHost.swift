import Foundation
internal import MC1FFIBindings
import os
import Synchronization

public extension UUID {
  private static let ffiByteCount = 16

  var ffiBytes: Data {
    withUnsafeBytes(of: uuid) { Data($0) }
  }

  init?(ffiBytes: Data) {
    guard ffiBytes.count == Self.ffiByteCount else { return nil }
    var raw: uuid_t = (0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    _ = withUnsafeMutableBytes(of: &raw) { destination in
      ffiBytes.copyBytes(to: destination)
    }
    self.init(uuid: raw)
  }
}

public protocol RustBridgeClock: Sendable {
  func monotonicMilliseconds() -> UInt64
  func unixSeconds() -> UInt32
  func sleep(milliseconds: UInt64) async throws
}

public struct SystemRustBridgeClock: RustBridgeClock, Sendable {
  private static let origin = ContinuousClock.now
  private static let millisecondsPerSecond: UInt64 = 1000
  private static let attosecondsPerMillisecond: Int64 = 1_000_000_000_000_000

  public init() {}

  public func monotonicMilliseconds() -> UInt64 {
    let elapsed = ContinuousClock.now - Self.origin
    let (seconds, attoseconds) = elapsed.components
    guard seconds >= 0 else { return 0 }
    let wholeSecondsMs = UInt64(seconds) * Self.millisecondsPerSecond
    let subsecondMs = UInt64(max(0, attoseconds) / Self.attosecondsPerMillisecond)
    return wholeSecondsMs + subsecondMs
  }

  public func unixSeconds() -> UInt32 {
    let epoch = Int64(Date().timeIntervalSince1970)
    return UInt32(clamping: max(0, epoch))
  }

  public func sleep(milliseconds: UInt64) async throws {
    let clampedMs = Int64(clamping: max(1, milliseconds))
    try await ContinuousClock().sleep(for: .milliseconds(clampedMs))
  }
}

extension EngineConnectionState {
  var generationOrNil: UInt64? {
    switch self {
    case let .disconnected(generation, _):
      generation
    case let .handshaking(generation, _):
      generation
    case let .syncing(generation, _, _, _, _):
      generation
    case let .ready(generation, _, _, _, _):
      generation
    }
  }

  var radioIDOrNil: UUID? {
    switch self {
    case let .syncing(_, radioId, _, _, _), let .ready(_, radioId, _, _, _):
      radioId.uuid
    case .disconnected, .handshaking:
      nil
    }
  }

  var disconnectReasonOrNil: AppleRustEngineBridge.LinkDropReason? {
    if case let .disconnected(_, reason) = self {
      return reason.map(AppleRustEngineBridge.LinkDropReason.init(ffi:))
    }
    return nil
  }

  var asConnectionPhase: RustRuntimeHost.ConnectionPhase {
    switch self {
    case let .disconnected(generation, reason):
      .disconnected(
        generation: generation,
        reason: reason.map(AppleRustEngineBridge.LinkDropReason.init(ffi:))
      )
    case let .handshaking(generation, endpoint):
      .handshaking(
        generation: generation,
        endpoint: endpoint.flatMap(ConnectionMethod.init(ffi:))
      )
    case let .syncing(generation, radioId, publicKey, endpoint, capabilities):
      .syncing(
        generation: generation,
        radioID: radioId.uuid,
        publicKey: publicKey.data,
        endpoint: endpoint.flatMap(ConnectionMethod.init(ffi:)),
        capabilities: RustRuntimeHost.RadioCapabilities(ffi: capabilities)
      )
    case let .ready(generation, radioId, publicKey, endpoint, capabilities):
      .ready(
        generation: generation,
        radioID: radioId.uuid,
        publicKey: publicKey.data,
        endpoint: endpoint.flatMap(ConnectionMethod.init(ffi:)),
        capabilities: RustRuntimeHost.RadioCapabilities(ffi: capabilities)
      )
    }
  }
}

public enum RustRuntimeError: Error, CustomStringConvertible, Sendable, Equatable {
  case deviceLocked
  case diskFull
  case unsupportedSchemaVersion(found: Int32, maxSupported: Int32)
  case backgroundDrainTimeout(activeReaders: UInt32)
  case closed
  case storageFailed(String)

  public var description: String {
    switch self {
    case .deviceLocked:
      "Device storage is locked."
    case .diskFull:
      "Not enough storage space available."
    case let .unsupportedSchemaVersion(found, maxSupported):
      "Unsupported database schema version \(found) (max supported \(maxSupported))."
    case let .backgroundDrainTimeout(activeReaders):
      "Background work timed out with \(activeReaders) active readers."
    case .closed:
      "Storage runtime is closed."
    case let .storageFailed(detail):
      detail
    }
  }
}

public final class RustRuntimeHost: Sendable {
  public static let rootDirectoryName = "mc1-rust"
  public static let dbSubdirectoryName = "db"
  public static let stagingSubdirectoryName = "staging"
  public static let sqliteFilePrefix = "mc1.sqlite"
  public static let readPoolConcurrency = 2
  public static let serialPoolConcurrency = 1
  public static let rxLogBufferCapacity = 256
  public static let pushEventBufferCapacity = 256
  public static let stateStreamBufferCapacity = 64
  public static let defaultBackgroundCheckpointTimeoutMs: UInt32 = 500
  public static let defaultSuspensionDrainTimeoutMs: UInt32 = 1500

  public struct BackgroundAssertionToken: Sendable {
    private let releaseHandler: @Sendable () async -> Void

    public init(release: @escaping @Sendable () async -> Void) {
      releaseHandler = release
    }

    public func release() async {
      await releaseHandler()
    }
  }

  public typealias BackgroundAssertionAcquirer = @Sendable (
    _ name: String,
    _ host: RustRuntimeHost
  ) async -> BackgroundAssertionToken?

  private static let backgroundAssertionAcquirerBox = Mutex<BackgroundAssertionAcquirer?>(nil)

  public static func setBackgroundAssertionAcquirer(_ acquirer: BackgroundAssertionAcquirer?) {
    backgroundAssertionAcquirerBox.withLock { $0 = acquirer }
  }

  private static let loggingInitialized: Void = {
    initLogging()
  }()

  public struct Paths: Sendable, Equatable {
    public let rootDirectory: URL
    public let dbDirectory: URL
    public let stagingDirectory: URL

    public init(rootDirectory: URL) {
      self.rootDirectory = rootDirectory
      dbDirectory = rootDirectory.appendingPathComponent(RustRuntimeHost.dbSubdirectoryName, isDirectory: true)
      stagingDirectory = rootDirectory.appendingPathComponent(RustRuntimeHost.stagingSubdirectoryName, isDirectory: true)
    }
  }

  public struct DirtyScope: OptionSet, Sendable, Hashable {
    public let rawValue: UInt8

    public init(rawValue: UInt8) {
      self.rawValue = rawValue
    }

    public static let messages = DirtyScope(rawValue: 1 << 0)
    public static let contacts = DirtyScope(rawValue: 1 << 1)
    public static let channels = DirtyScope(rawValue: 1 << 2)
    public static let rooms = DirtyScope(rawValue: 1 << 3)
    public static let watchlist = DirtyScope(rawValue: 1 << 4)
    public static let devices = DirtyScope(rawValue: 1 << 5)
    public static let rxLog = DirtyScope(rawValue: 1 << 6)
    public static let settings = DirtyScope(rawValue: 1 << 7)
    public static let all: DirtyScope = [
      .messages, .contacts, .channels, .rooms, .watchlist, .devices, .rxLog, .settings
    ]
  }

  public struct DirtyScopeEpochs: Sendable, Equatable, Hashable {
    public let messages: UInt64
    public let contacts: UInt64
    public let channels: UInt64
    public let rooms: UInt64
    public let watchlist: UInt64
    public let devices: UInt64
    public let rxLog: UInt64
    public let settings: UInt64

    public init(
      messages: UInt64 = 0,
      contacts: UInt64 = 0,
      channels: UInt64 = 0,
      rooms: UInt64 = 0,
      watchlist: UInt64 = 0,
      devices: UInt64 = 0,
      rxLog: UInt64 = 0,
      settings: UInt64 = 0
    ) {
      self.messages = messages
      self.contacts = contacts
      self.channels = channels
      self.rooms = rooms
      self.watchlist = watchlist
      self.devices = devices
      self.rxLog = rxLog
      self.settings = settings
    }

    public func bumping(_ scopesBits: UInt8) -> DirtyScopeEpochs {
      let scopes = DirtyScope(rawValue: scopesBits)
      return DirtyScopeEpochs(
        messages: scopes.contains(.messages) ? messages &+ 1 : messages,
        contacts: scopes.contains(.contacts) ? contacts &+ 1 : contacts,
        channels: scopes.contains(.channels) ? channels &+ 1 : channels,
        rooms: scopes.contains(.rooms) ? rooms &+ 1 : rooms,
        watchlist: scopes.contains(.watchlist) ? watchlist &+ 1 : watchlist,
        devices: scopes.contains(.devices) ? devices &+ 1 : devices,
        rxLog: scopes.contains(.rxLog) ? rxLog &+ 1 : rxLog,
        settings: scopes.contains(.settings) ? settings &+ 1 : settings
      )
    }
  }

  public enum ChangedConversationKey: Sendable, Equatable, Hashable {
    case direct(radioID: UUID, contactID: UUID)
    case channel(radioID: UUID, channelID: UUID)
    case room(radioID: UUID, roomMembershipID: UUID)

    public var radioID: UUID {
      switch self {
      case let .direct(radioID, _),
           let .channel(radioID, _),
           let .room(radioID, _):
        radioID
      }
    }

    init?(ffi: FfiConversationKey) {
      switch ffi {
      case let .direct(radioId, contactId):
        guard let contactID = UUID(ffiBytes: contactId) else { return nil }
        self = .direct(radioID: radioId.uuid, contactID: contactID)
      case let .channel(radioId, channelId):
        self = .channel(radioID: radioId.uuid, channelID: channelId.uuid)
      case let .room(radioId, roomMembershipId):
        guard let membershipID = UUID(ffiBytes: roomMembershipId) else { return nil }
        self = .room(radioID: radioId.uuid, roomMembershipID: membershipID)
      }
    }
  }

  public struct ScopedInvalidation: Sendable, Equatable, Hashable {
    public let radioID: UUID?
    public let dirtyScopesBits: UInt8

    public init(radioID: UUID?, dirtyScopesBits: UInt8) {
      self.radioID = radioID
      self.dirtyScopesBits = dirtyScopesBits
    }

    public var dirtyScopes: DirtyScope {
      DirtyScope(rawValue: dirtyScopesBits)
    }

    init(ffi: FfiScopedInvalidation) {
      radioID = ffi.radioId?.uuid
      dirtyScopesBits = ffi.dirtyScopesBits
    }
  }

  public struct InvalidationBatch: Sendable, Equatable, Hashable {
    public let dirtyScopesBits: UInt8
    public let droppedDirtyScopesBits: UInt8
    public let scopedInvalidations: [ScopedInvalidation]
    public let changedConversations: [ChangedConversationKey]
    public let changedConversationsOverflowed: Bool

    public init(
      dirtyScopesBits: UInt8,
      droppedDirtyScopesBits: UInt8 = 0,
      scopedInvalidations: [ScopedInvalidation] = [],
      changedConversations: [ChangedConversationKey] = [],
      changedConversationsOverflowed: Bool = false
    ) {
      self.dirtyScopesBits = dirtyScopesBits
      self.droppedDirtyScopesBits = droppedDirtyScopesBits
      self.scopedInvalidations = scopedInvalidations
      self.changedConversations = changedConversations
      self.changedConversationsOverflowed = changedConversationsOverflowed
    }

    public var dirtyScopes: DirtyScope {
      DirtyScope(rawValue: dirtyScopesBits)
    }

    public var droppedDirtyScopes: DirtyScope {
      DirtyScope(rawValue: droppedDirtyScopesBits)
    }

    public var isEmpty: Bool {
      dirtyScopesBits == 0
        && droppedDirtyScopesBits == 0
        && scopedInvalidations.isEmpty
        && changedConversations.isEmpty
        && !changedConversationsOverflowed
    }

    public func dirtyScopes(for radioID: UUID) -> DirtyScope {
      if scopedInvalidations.isEmpty {
        return dirtyScopes
      }
      var bits: UInt8 = 0
      for entry in scopedInvalidations where entry.radioID == nil || entry.radioID == radioID {
        bits |= entry.dirtyScopesBits
      }
      return DirtyScope(rawValue: bits)
    }

    public func changedConversations(for radioID: UUID) -> [ChangedConversationKey] {
      changedConversations.filter { $0.radioID == radioID }
    }
  }

  public struct BackgroundCheckpointSummary: Sendable, Equatable {
    public let busy: Int64
    public let logFrames: Int64
    public let checkpointedFrames: Int64

    public init(busy: Int64, logFrames: Int64, checkpointedFrames: Int64) {
      self.busy = busy
      self.logFrames = logFrames
      self.checkpointedFrames = checkpointedFrames
    }
  }

  public struct BackgroundWorkToken: Sendable {
    private let id: UInt64
    let ffiCancelToken: FfiCancelToken
    private let onFinish: @Sendable (UInt64) -> Void

    init(id: UInt64, ffiCancelToken: FfiCancelToken, onFinish: @escaping @Sendable (UInt64) -> Void) {
      self.id = id
      self.ffiCancelToken = ffiCancelToken
      self.onFinish = onFinish
    }

    public var isCancelled: Bool {
      ffiCancelToken.isCancelled()
    }

    public func cancel() {
      ffiCancelToken.cancel()
    }

    public func finish() {
      onFinish(id)
    }
  }

  public struct RadioCapabilities: Sendable, Equatable, Hashable {
    public let firmwareVersion: UInt8
    public let firmwareVersionString: String
    public let manufacturerName: String
    public let maxContacts: UInt16
    public let maxChannels: UInt8
    public let clientRepeat: Bool

    public init(
      firmwareVersion: UInt8,
      firmwareVersionString: String,
      manufacturerName: String,
      maxContacts: UInt16,
      maxChannels: UInt8,
      clientRepeat: Bool
    ) {
      self.firmwareVersion = firmwareVersion
      self.firmwareVersionString = firmwareVersionString
      self.manufacturerName = manufacturerName
      self.maxContacts = maxContacts
      self.maxChannels = maxChannels
      self.clientRepeat = clientRepeat
    }

    init(ffi: MC1FFIBindings.RadioCapabilities) {
      firmwareVersion = ffi.firmwareVersion
      firmwareVersionString = ffi.firmwareVersionString
      manufacturerName = ffi.manufacturerName
      maxContacts = ffi.maxContacts
      maxChannels = ffi.maxChannels
      clientRepeat = ffi.clientRepeat
    }
  }

  public enum ConnectionPhase: Sendable, Equatable {
    case disconnected(generation: UInt64?, reason: AppleRustEngineBridge.LinkDropReason? = nil)
    case handshaking(generation: UInt64, endpoint: ConnectionMethod? = nil)
    case syncing(
      generation: UInt64,
      radioID: UUID,
      publicKey: Data,
      endpoint: ConnectionMethod?,
      capabilities: RadioCapabilities
    )
    case ready(
      generation: UInt64,
      radioID: UUID,
      publicKey: Data,
      endpoint: ConnectionMethod?,
      capabilities: RadioCapabilities
    )

    public var activeGeneration: UInt64? {
      switch self {
      case .disconnected:
        nil
      case let .handshaking(generation, _),
           let .syncing(generation, _, _, _, _),
           let .ready(generation, _, _, _, _):
        generation
      }
    }

    public var radioID: UUID? {
      switch self {
      case let .syncing(_, radioID, _, _, _),
           let .ready(_, radioID, _, _, _):
        radioID
      case .disconnected, .handshaking:
        nil
      }
    }

    public var endpoint: ConnectionMethod? {
      switch self {
      case .disconnected:
        nil
      case let .handshaking(_, endpoint),
           let .syncing(_, _, _, endpoint, _),
           let .ready(_, _, _, endpoint, _):
        endpoint
      }
    }

    public var capabilities: RadioCapabilities? {
      switch self {
      case let .syncing(_, _, _, _, capabilities),
           let .ready(_, _, _, _, capabilities):
        capabilities
      case .disconnected, .handshaking:
        nil
      }
    }

    public var disconnectReason: AppleRustEngineBridge.LinkDropReason? {
      if case let .disconnected(_, reason) = self {
        return reason
      }
      return nil
    }
  }

  public enum ActiveSyncStage: Sendable, Equatable {
    case idle
    case contactsAndChannels
    case pollingMessages
  }

  public enum WatchlistPhase: Sendable, Equatable {
    case checkingStatus
    case loggingInDirect
    case fetchingStatus
    case fetchingFirmware
    case fetchingTelemetry
  }

  public enum WatchlistPartialMissing: Sendable, Equatable {
    case battery
    case firmware
  }

  public enum WatchlistTargetOutcome: Sendable, Equatable {
    case succeeded
    case partial(WatchlistPartialMissing)
    case failed(RustWatchlistFailure.Kind)
    case cancelled
  }

  public enum WatchlistEvent: Sendable, Equatable {
    case refreshStarted(radioID: UUID, total: Int)
    case phaseChanged(radioID: UUID, contactID: UUID, phase: WatchlistPhase)
    case targetCompleted(radioID: UUID, contactID: UUID, outcome: WatchlistTargetOutcome, completed: Int, total: Int)
    case failuresUpdated(radioID: UUID, failures: [RustWatchlistFailure])
    case refreshFinished(radioID: UUID, cancelled: Bool, completed: Int, total: Int)
  }

  struct TransportSinkToken: Equatable, Sendable {
    let id: UInt64
  }

  typealias TransportBatchHandler = @Sendable ([TransportDirective], FfiDeadlineUpdate) -> Void

  private static let discoverBufferCapacity = 128

  private final class DomainClients: Sendable {
    let dataStore: RustDataStore
    let debugLogBuffer: DebugLogBuffer
    let contactService: ContactService
    let messageService: MessageService
    let channelService: ChannelService
    let settingsService: SettingsService
    let deviceService: DeviceService
    let advertisementService: AdvertisementService
    let binaryProtocolService: BinaryProtocolService
    let rxLogService: RxLogService
    let heardRepeatsService: HeardRepeatsService
    let nodeConfigService: NodeConfigService
    let remoteNodeService: RemoteNodeService
    let roomServerService: RoomServerService
    let discoverHub: StreamBroadcastHub<DiscoverResponse>
    private let pushRouterTask: Mutex<Task<Void, Never>?>

    init(host: RustRuntimeHost, pushStream: AsyncStream<PushEvent>) {
      let store = RustDataStore(host: host)
      dataStore = store
      debugLogBuffer = DebugLogBuffer(dataStore: store)
      contactService = ContactService(host: host, dataStore: store)
      messageService = MessageService(host: host, radioID: nil, dataStore: store)
      channelService = ChannelService(host: host, dataStore: store)
      settingsService = SettingsService(host: host, radioID: nil, dataStore: store)
      deviceService = DeviceService(dataStore: store)
      advertisementService = AdvertisementService(host: host, radioID: nil, dataStore: store)
      binaryProtocolService = BinaryProtocolService(host: host, radioID: nil)
      rxLogService = RxLogService(host: host, radioID: nil, dataStore: store)
      heardRepeatsService = HeardRepeatsService()
      nodeConfigService = NodeConfigService(host: host)
      let remoteNode = RemoteNodeService(host: host, dataStore: store)
      remoteNodeService = remoteNode
      roomServerService = RoomServerService(host: host, dataStore: store, radioID: nil)
      discoverHub = StreamBroadcastHub<DiscoverResponse>(
        bufferingPolicy: .bufferingNewest(RustRuntimeHost.discoverBufferCapacity)
      )

      let targets = PushRouterTargets(
        discoverHub: discoverHub,
        advertisementService: advertisementService,
        contactService: contactService,
        channelService: channelService,
        messageService: messageService,
        rxLogService: rxLogService,
        heardRepeatsService: heardRepeatsService,
        remoteNodeService: remoteNode,
        roomServerService: roomServerService
      )
      let router = Task.detached {
        for await event in pushStream {
          guard !Task.isCancelled else { break }
          await Self.routePushEvent(event, targets: targets)
        }
      }
      pushRouterTask = Mutex(router)
    }

    func shutdown() {
      pushRouterTask.withLock { task in
        task?.cancel()
        task = nil
      }
      discoverHub.close()
      settingsService.closeEvents()
      roomServerService.closeEvents()
      messageService.closeEventStreams()
      heardRepeatsService.stopEventMonitoring()
      rxLogService.stopEventMonitoring()
      let contacts = contactService
      let ads = advertisementService
      let remote = remoteNodeService
      let device = deviceService
      let logBuffer = debugLogBuffer
      Task {
        await contacts.stopEventMonitoring()
        await ads.stopEventMonitoring()
        await remote.stopEventMonitoring()
        await device.stopMonitoring()
        await logBuffer.discardPendingEntries()
      }
    }

    private struct PushRouterTargets: Sendable {
      let discoverHub: StreamBroadcastHub<DiscoverResponse>
      let advertisementService: AdvertisementService
      let contactService: ContactService
      let channelService: ChannelService
      let messageService: MessageService
      let rxLogService: RxLogService
      let heardRepeatsService: HeardRepeatsService
      let remoteNodeService: RemoteNodeService
      let roomServerService: RoomServerService
    }

    private static func routePushEvent(
      _ event: PushEvent,
      targets: PushRouterTargets
    ) async {
      switch event {
      case let .connectionStateChanged(.disconnected(generation, _)):
        await targets.remoteNodeService.clearActiveKeepAliveOnDisconnect(generation: generation)

      case let .meshDiscoverResponse(ffiResponse):
        targets.discoverHub.publish(DiscoverResponse(ffi: ffiResponse))

      case let .channelSlotOccupantsChanged(eventRadioID, changedSlots):
        if !changedSlots.isEmpty {
          await targets.channelService.handleSlotOccupantsChanged(
            radioID: eventRadioID.uuid,
            slots: Set(changedSlots)
          )
        }

      case let .messagesRegionUpdated(rawIDs):
        targets.rxLogService.publishRegionUpdates(rawIDs: rawIDs)

      case let .heardRepeatRecorded(rawMessageID, count):
        targets.heardRepeatsService.publish(rawMessageID: rawMessageID, count: count)

      case let .messageStatusResolved(rawID, status, roundTripTime, timestampUpdated):
        targets.messageService.publishStatusResolved(
          rawID: rawID,
          status: status,
          roundTripTime: roundTripTime,
          timestampUpdated: timestampUpdated
        )

      case let .messageRetrying(rawID, attempt, maxAttempts):
        if let messageID = UUID(ffiBytes: rawID) {
          targets.messageService.publishStatusEvent(
            .retrying(messageID: messageID, attempt: Int(attempt), maxAttempts: Int(maxAttempts))
          )
        }

      case let .messageResent(rawID):
        if let messageID = UUID(ffiBytes: rawID) {
          targets.messageService.publishStatusEvent(.resent(messageID: messageID))
        }

      case let .routingChanged(rawContactID):
        await targets.messageService.handleRoutingChanged(rawContactID: rawContactID)

      case let .reactionCommitted(_, rawMessageID, summary, _, _):
        if let messageID = UUID(ffiBytes: rawMessageID) {
          targets.messageService.publishStatusEvent(.reactionAccepted(messageID: messageID, summary: summary))
        }

      case let .reactionStatusResolved(
        _,
        rawReactionID,
        rawMessageID,
        ffiStatus,
        rawSummary,
        rawContactID,
        rawChannelID
      ):
        if let reactionID = UUID(ffiBytes: rawReactionID),
           let messageID = UUID(ffiBytes: rawMessageID) {
          targets.messageService.publishStatusEvent(
            .reactionStatusResolved(
              reactionID: reactionID,
              messageID: messageID,
              status: ReactionStatus(ffi: ffiStatus),
              summary: ReactionSummaryItem.parse(rawSummary),
              contactID: rawContactID.flatMap(UUID.init(ffiBytes:)),
              channelID: rawChannelID.flatMap(UUID.init(ffiBytes:))
            )
          )
        }

      case let .reactionDeleted(
        _,
        rawReactionID,
        rawMessageID,
        rawSummary,
        rawContactID,
        rawChannelID
      ):
        if let reactionID = UUID(ffiBytes: rawReactionID),
           let messageID = UUID(ffiBytes: rawMessageID) {
          targets.messageService.publishStatusEvent(
            .reactionDeleted(
              reactionID: reactionID,
              messageID: messageID,
              summary: ReactionSummaryItem.parse(rawSummary),
              contactID: rawContactID.flatMap(UUID.init(ffiBytes:)),
              channelID: rawChannelID.flatMap(UUID.init(ffiBytes:))
            )
          )
        }

      case let .roomMembershipUpdated(rawRoomMembershipID, isConnected, _):
        targets.remoteNodeService.publishSessionState(rawSessionID: rawRoomMembershipID, isConnected: isConnected)
        if !isConnected {
          await targets.remoteNodeService.clearActiveKeepAlive(matchingRawID: rawRoomMembershipID)
        }

      case let .remoteAdminTargetUpdated(rawTargetID, isConnected, _):
        targets.remoteNodeService.publishSessionState(rawSessionID: rawTargetID, isConnected: isConnected)

      case let .roomMembershipRemoved(rawRoomMembershipID):
        targets.remoteNodeService.publishSessionState(rawSessionID: rawRoomMembershipID, isConnected: false)
        await targets.remoteNodeService.clearActiveKeepAlive(matchingRawID: rawRoomMembershipID)

      case let .remoteAdminTargetRemoved(rawTargetID):
        targets.remoteNodeService.publishSessionState(rawSessionID: rawTargetID, isConnected: false)

      case let .roomMessageStatusUpdated(_, rawMessageID, status):
        targets.roomServerService.publishMessageStatus(rawMessageID: rawMessageID, status: status)

      case let .roomConnectionRecovered(rawRoomMembershipID):
        targets.roomServerService.publishConnectionRecovered(rawSessionID: rawRoomMembershipID)

      case let .contactsDeleted(_, _, clearStorageFull):
        if clearStorageFull {
          targets.contactService.publishNodeDeleted()
        }
        await targets.advertisementService.handlePushEvent(event)

      case .contactAdvertisementApplied, .nodeStorageFullChanged,
           .newContactDiscovered, .orphanDirectMessagesAdopted:
        await targets.advertisementService.handlePushEvent(event)

      case .connectionStateChanged, .inboundMessageCommitted, .roomMessageCommitted,
           .syncActivityEnded, .syncCompleted, .inboundCliResponse, .radioWiFiChanged,
           .identityImportSucceeded, .identityImportFailed,
           .syncActivityStarted, .syncExhausted, .radioEraseDeferred,
           .watchlistRefreshStarted, .watchlistPhaseChanged, .watchlistTargetCompleted,
           .watchlistFailuresUpdated, .watchlistRefreshFinished,
           .meshBattery, .meshTraceData, .traceSnrObserved, .rxLogEntryRecorded:
        break
      }
    }
  }

  private final class Core: Sendable {
    let paths: Paths
    let runtime: Mc1Runtime
    let secretStore: KeychainFfiSecretStore
    let clock: any RustBridgeClock
    let inlineImageDimensionsStore: InlineImageDimensionsStore
    let readQueues = (
      DispatchQueue(label: "com.mc1.rust.read.0", qos: .userInitiated),
      DispatchQueue(label: "com.mc1.rust.read.1", qos: .userInitiated)
    )
    let readLaneToggle = Mutex(false)
    let writeQueue = DispatchQueue(label: "com.mc1.rust.write", qos: .userInitiated)
    let backupQueue = DispatchQueue(label: "com.mc1.rust.backup", qos: .userInitiated)
    let lifecycleQueue = DispatchQueue(
      label: "com.mc1.rust.lifecycle",
      qos: .userInitiated,
      attributes: .concurrent
    )
    let protectedDataQueue = DispatchQueue(
      label: "com.mc1.rust.protected-data",
      qos: .userInitiated
    )
    let transportRelay: TransportRelay
    let pushEventHub: PushEventBroadcastHub
    let syncStageHub: ReplayStreamHub<SyncStageState>
    let radioWiFiRebootPendingHub: ReplayStreamHub<Set<UUID>>
    let rxLogHub: StreamBroadcastHub<RxLogEntryDto>
    let rxPulseHub: StreamBroadcastHub<RxPacketPulse>
    let connectionStateHub: ReplayStreamHub<EngineConnectionState>
    let dirtyEpochHub: ReplayStreamHub<DirtyScopeEpochs>
    let invalidationHub: StreamBroadcastHub<InvalidationBatch>
    let backgroundRegistry = BackgroundWorkRegistry()
    let closedFlag = Mutex(false)
    let traceTagCounter = Mutex<UInt32>(1)
    let domainClientsBox = Mutex<DomainClients?>(nil)

    init(
      paths: Paths,
      runtime: Mc1Runtime,
      secretStore: KeychainFfiSecretStore,
      clock: any RustBridgeClock,
      inlineImageDimensionsStore: InlineImageDimensionsStore,
      transportRelay: TransportRelay,
      pushEventHub: PushEventBroadcastHub,
      syncStageHub: ReplayStreamHub<SyncStageState>,
      radioWiFiRebootPendingHub: ReplayStreamHub<Set<UUID>>,
      rxLogHub: StreamBroadcastHub<RxLogEntryDto>,
      rxPulseHub: StreamBroadcastHub<RxPacketPulse>,
      connectionStateHub: ReplayStreamHub<EngineConnectionState>,
      dirtyEpochHub: ReplayStreamHub<DirtyScopeEpochs>,
      invalidationHub: StreamBroadcastHub<InvalidationBatch>
    ) {
      self.paths = paths
      self.runtime = runtime
      self.secretStore = secretStore
      self.clock = clock
      self.inlineImageDimensionsStore = inlineImageDimensionsStore
      self.transportRelay = transportRelay
      self.pushEventHub = pushEventHub
      self.syncStageHub = syncStageHub
      self.radioWiFiRebootPendingHub = radioWiFiRebootPendingHub
      self.rxLogHub = rxLogHub
      self.rxPulseHub = rxPulseHub
      self.connectionStateHub = connectionStateHub
      self.dirtyEpochHub = dirtyEpochHub
      self.invalidationHub = invalidationHub
    }
  }

  public let paths: Paths
  let runtime: Mc1Runtime
  let secretStore: KeychainFfiSecretStore
  public let clock: any RustBridgeClock
  public let inlineImageDimensionsStore: InlineImageDimensionsStore

  private let logger = PersistentLogger(subsystem: "com.mc1", category: "RustRuntimeHost")
  private let core: Core
  /// Only the public handle owns shutdown so `DomainClients` referencing a non-owning view cannot cycle.
  private let ownsLifecycle: Bool

  private var readQueues: (DispatchQueue, DispatchQueue) { core.readQueues }
  private var writeQueue: DispatchQueue { core.writeQueue }
  private var backupQueue: DispatchQueue { core.backupQueue }
  private var lifecycleQueue: DispatchQueue { core.lifecycleQueue }
  private var protectedDataQueue: DispatchQueue { core.protectedDataQueue }
  private var transportRelay: TransportRelay { core.transportRelay }
  private var pushEventHub: PushEventBroadcastHub { core.pushEventHub }
  private var syncStageHub: ReplayStreamHub<SyncStageState> { core.syncStageHub }
  private var radioWiFiRebootPendingHub: ReplayStreamHub<Set<UUID>> { core.radioWiFiRebootPendingHub }
  private var rxLogHub: StreamBroadcastHub<RxLogEntryDto> { core.rxLogHub }
  private var rxPulseHub: StreamBroadcastHub<RxPacketPulse> { core.rxPulseHub }
  private var connectionStateHub: ReplayStreamHub<EngineConnectionState> { core.connectionStateHub }
  private var dirtyEpochHub: ReplayStreamHub<DirtyScopeEpochs> { core.dirtyEpochHub }
  private var invalidationHub: StreamBroadcastHub<InvalidationBatch> { core.invalidationHub }
  private var backgroundRegistry: BackgroundWorkRegistry { core.backgroundRegistry }

  private init(core: Core, ownsLifecycle: Bool) {
    self.core = core
    self.ownsLifecycle = ownsLifecycle
    paths = core.paths
    runtime = core.runtime
    secretStore = core.secretStore
    clock = core.clock
    inlineImageDimensionsStore = core.inlineImageDimensionsStore
  }

  deinit {
    if ownsLifecycle {
      shutdown()
    }
  }

  public static func defaultRootDirectory(fileManager: FileManager = .default) throws -> URL {
    let appSupport = try fileManager.url(
      for: .applicationSupportDirectory,
      in: .userDomainMask,
      appropriateFor: nil,
      create: true
    )
    return appSupport.appendingPathComponent(rootDirectoryName, isDirectory: true)
  }

  public static func configureStorageDirectories(
    rootDirectory: URL,
    fileManager: FileManager = .default
  ) throws -> Paths {
    let paths = Paths(rootDirectory: rootDirectory)
    for directory in [paths.rootDirectory, paths.dbDirectory, paths.stagingDirectory] {
      try fileManager.createDirectory(
        at: directory,
        withIntermediateDirectories: true,
        attributes: [.protectionKey: StorageFileProtection.backgroundAccessibleProtection]
      )
      try StorageFileProtection.applyBackgroundAccessibleNoBackup(to: directory, fileManager: fileManager)
    }

    try protectSQLiteFiles(in: paths.dbDirectory, fileManager: fileManager)
    return paths
  }

  private static func protectSQLiteFiles(
    in dbDirectory: URL,
    fileManager: FileManager
  ) throws {
    let dbEntries = try fileManager.contentsOfDirectory(
      at: dbDirectory,
      includingPropertiesForKeys: nil,
      options: []
    )
    for entry in dbEntries where entry.lastPathComponent.hasPrefix(sqliteFilePrefix) {
      try StorageFileProtection.applyBackgroundAccessibleNoBackup(to: entry, fileManager: fileManager)
    }
  }

  public static func openDefault(
    isProtectedDataAvailable: Bool,
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    fileManager: FileManager = .default
  ) throws -> RustRuntimeHost {
    let root = try defaultRootDirectory(fileManager: fileManager)
    return try open(
      rootDirectory: root,
      isProtectedDataAvailable: isProtectedDataAvailable,
      clock: clock,
      keychainClient: .live,
      inlineImageDimensionsURL: nil,
      fileManager: fileManager
    )
  }

  public static func open(
    rootDirectory: URL,
    isProtectedDataAvailable: Bool = true,
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    fileManager: FileManager = .default
  ) throws -> RustRuntimeHost {
    try open(
      rootDirectory: rootDirectory,
      isProtectedDataAvailable: isProtectedDataAvailable,
      clock: clock,
      keychainClient: .live,
      inlineImageDimensionsURL: rootDirectory.appendingPathComponent("InlineImageDimensions.json"),
      fileManager: fileManager
    )
  }

  static func open(
    rootDirectory: URL,
    isProtectedDataAvailable: Bool = true,
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    keychainClient: KeychainService.Client,
    inlineImageDimensionsURL: URL? = nil,
    fileManager: FileManager = .default
  ) throws -> RustRuntimeHost {
    _ = loggingInitialized
    let paths = try configureStorageDirectories(rootDirectory: rootDirectory, fileManager: fileManager)
    let resolvedDimensionsURL = inlineImageDimensionsURL
      ?? (rootDirectory == (try? defaultRootDirectory(fileManager: fileManager))
        ? nil
        : rootDirectory.appendingPathComponent("InlineImageDimensions.json"))
    let dimensionsStore = InlineImageDimensionsStore(fileURL: resolvedDimensionsURL)
    let transportRelay = TransportRelay()
    let pushEventHub = PushEventBroadcastHub(
      bufferingPolicy: .bufferingNewest(pushEventBufferCapacity)
    )
    let syncStageHub = ReplayStreamHub<SyncStageState>(
      initial: SyncStageState(),
      bufferingPolicy: .bufferingNewest(stateStreamBufferCapacity)
    )
    let radioWiFiRebootPendingHub = ReplayStreamHub<Set<UUID>>(
      initial: [],
      bufferingPolicy: .bufferingNewest(stateStreamBufferCapacity)
    )
    let rxLogHub = StreamBroadcastHub<RxLogEntryDto>(
      bufferingPolicy: .bufferingNewest(rxLogBufferCapacity)
    )
    let rxPulseHub = StreamBroadcastHub<RxPacketPulse>(
      bufferingPolicy: .bufferingNewest(rxLogBufferCapacity)
    )
    let connectionStateHub = ReplayStreamHub<EngineConnectionState>(
      initial: .disconnected(generation: nil, reason: nil),
      bufferingPolicy: .bufferingNewest(stateStreamBufferCapacity)
    )
    let dirtyEpochHub = ReplayStreamHub<DirtyScopeEpochs>(
      initial: DirtyScopeEpochs(),
      bufferingPolicy: .bufferingNewest(1)
    )
    let invalidationHub = StreamBroadcastHub<InvalidationBatch>(
      bufferingPolicy: .bufferingNewest(pushEventBufferCapacity)
    )
    let observer = EventObserver(
      transportRelay: transportRelay,
      pushEventHub: pushEventHub,
      syncStageHub: syncStageHub,
      radioWiFiRebootPendingHub: radioWiFiRebootPendingHub,
      rxLogHub: rxLogHub,
      rxPulseHub: rxPulseHub,
      connectionStateHub: connectionStateHub,
      dirtyEpochHub: dirtyEpochHub,
      invalidationHub: invalidationHub
    )
    let secretStore = KeychainFfiSecretStore(client: keychainClient)
    let runtime: Mc1Runtime
    do {
      runtime = try Mc1Runtime.open(
        dbDir: paths.dbDirectory.path,
        stagingDir: paths.stagingDirectory.path,
        observer: observer,
        secretStore: secretStore,
        initialDeviceLocked: !isProtectedDataAvailable
      )
    } catch {
      throw RustErrorBridge.mapRuntimeError(error)
    }
    rxLogHub.setActiveSubscribersChangedObserver { [weak runtime] enabled in
      runtime?.setRxLogStreamingEnabled(enabled: enabled)
    }
    try? protectSQLiteFiles(in: paths.dbDirectory, fileManager: fileManager)
    let core = Core(
      paths: paths,
      runtime: runtime,
      secretStore: secretStore,
      clock: clock,
      inlineImageDimensionsStore: dimensionsStore,
      transportRelay: transportRelay,
      pushEventHub: pushEventHub,
      syncStageHub: syncStageHub,
      radioWiFiRebootPendingHub: radioWiFiRebootPendingHub,
      rxLogHub: rxLogHub,
      rxPulseHub: rxPulseHub,
      connectionStateHub: connectionStateHub,
      dirtyEpochHub: dirtyEpochHub,
      invalidationHub: invalidationHub
    )
    let clients = DomainClients(
      host: RustRuntimeHost(core: core, ownsLifecycle: false),
      pushStream: pushEventHub.makeStream()
    )
    core.domainClientsBox.withLock { $0 = clients }
    return RustRuntimeHost(core: core, ownsLifecycle: true)
  }

  // MARK: - Process-Lifetime Domain Clients

  public var dataStore: RustDataStore {
    core.domainClientsBox.withLock { $0 }?.dataStore ?? RustDataStore(host: self)
  }

  public var debugLogBuffer: DebugLogBuffer {
    core.domainClientsBox.withLock { $0 }?.debugLogBuffer ?? DebugLogBuffer(dataStore: nil)
  }

  public var contactService: ContactService {
    core.domainClientsBox.withLock { $0 }?.contactService ?? ContactService(host: self)
  }

  public var messageService: MessageService {
    core.domainClientsBox.withLock { $0 }?.messageService ?? MessageService(host: self)
  }

  public var channelService: ChannelService {
    core.domainClientsBox.withLock { $0 }?.channelService ?? ChannelService(host: self)
  }

  public var settingsService: SettingsService {
    core.domainClientsBox.withLock { $0 }?.settingsService ?? SettingsService(host: self, radioID: nil)
  }

  public var deviceService: DeviceService {
    core.domainClientsBox.withLock { $0 }?.deviceService ?? DeviceService(dataStore: dataStore)
  }

  public var advertisementService: AdvertisementService {
    core.domainClientsBox.withLock { $0 }?.advertisementService ?? AdvertisementService(host: self)
  }

  public var binaryProtocolService: BinaryProtocolService {
    core.domainClientsBox.withLock { $0 }?.binaryProtocolService ?? BinaryProtocolService(host: self)
  }

  public var rxLogService: RxLogService {
    core.domainClientsBox.withLock { $0 }?.rxLogService ?? RxLogService(host: self)
  }

  public var heardRepeatsService: HeardRepeatsService {
    core.domainClientsBox.withLock { $0 }?.heardRepeatsService ?? HeardRepeatsService()
  }

  public var nodeConfigService: NodeConfigService {
    core.domainClientsBox.withLock { $0 }?.nodeConfigService ?? NodeConfigService(host: self)
  }

  public var remoteNodeService: RemoteNodeService {
    core.domainClientsBox.withLock { $0 }?.remoteNodeService ?? RemoteNodeService(host: self)
  }

  public var repeaterAdminService: RemoteAdminService {
    RemoteAdminService(host: self, remoteNodeService: remoteNodeService, dataStore: dataStore, radioID: nil, role: .repeater)
  }

  public var roomAdminService: RemoteAdminService {
    RemoteAdminService(host: self, remoteNodeService: remoteNodeService, dataStore: dataStore, radioID: nil, role: .roomServer)
  }

  public var roomServerService: RoomServerService {
    core.domainClientsBox.withLock { $0 }?.roomServerService ?? RoomServerService(host: self, radioID: nil)
  }

  public func discoverResponses() -> AsyncStream<DiscoverResponse> {
    discoverResponses(scopedTo: nil)
  }

  func discoverResponses(scopedTo token: CancellationToken?) -> AsyncStream<DiscoverResponse> {
    guard !isClosed, let hub = core.domainClientsBox.withLock({ $0?.discoverHub }) else {
      return AsyncStream { $0.finish() }
    }
    return hub.makeStream(scopedTo: token)
  }

  public func sendNodeDiscoverRequest(
    radioID: UUID,
    filter: UInt8,
    prefixOnly: Bool = false,
    tag: UInt32
  ) async throws -> UInt32 {
    guard connectionState.radioIDOrNil == radioID else {
      throw MeshCoreError.notConnected
    }
    do {
      return try await runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.sendNodeDiscoverRequest(
          filter: UInt32(filter),
          prefixOnly: prefixOnly,
          tag: tag,
          sinceSecs: nil,
          clock: clock,
          cancel: cancel
        )
      }
    } catch {
      throw RustErrorBridge.mapMeshCoreError(error)
    }
  }

  public func discoverRegions(
    radioID: UUID,
    knownRegions: [String]
  ) async -> RegionDiscoveryService.Outcome {
    guard !isClosed, connectionState.radioIDOrNil == radioID else {
      return .sendFailed
    }
    let tag = nextTraceTag()
    do {
      let outcome = try await runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.discoverRegions(
          knownRegions: knownRegions,
          tag: tag,
          clock: clock,
          cancel: cancel
        )
      }
      return RegionDiscoveryService.Outcome(ffi: outcome)
    } catch {
      return .sendFailed
    }
  }

  public var isClosed: Bool {
    core.closedFlag.withLock { $0 }
  }

  public var dirtyEpochs: DirtyScopeEpochs {
    dirtyEpochHub.current
  }

  public var connectionPhase: ConnectionPhase {
    connectionStateHub.current.asConnectionPhase
  }

  var connectionState: EngineConnectionState {
    connectionStateHub.current
  }

  public func dirtyEpochUpdates() -> AsyncStream<DirtyScopeEpochs> {
    dirtyEpochHub.makeStream()
  }

  public func invalidationUpdates() -> AsyncStream<InvalidationBatch> {
    invalidationHub.makeStream()
  }

  func invalidationUpdates(scopedTo token: CancellationToken?) -> AsyncStream<InvalidationBatch> {
    invalidationHub.makeStream(scopedTo: token)
  }

  public func connectionPhaseUpdates() -> AsyncStream<ConnectionPhase> {
    let rawStream = connectionStateHub.makeStream()
    return AsyncStream { continuation in
      let forwardingTask = Task {
        for await state in rawStream {
          continuation.yield(state.asConnectionPhase)
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        forwardingTask.cancel()
      }
    }
  }

  func connectionStates() -> AsyncStream<EngineConnectionState> {
    connectionStateHub.makeStream()
  }

  func setConnectionStateObserver(_ observer: (@Sendable (EngineConnectionState) -> Void)?) {
    connectionStateHub.setTransitionObserver(observer)
  }

  func pushEvents() -> AsyncStream<PushEvent> {
    pushEventHub.makeStream()
  }

  func syncStageUpdates() -> (SyncStageState, AsyncStream<SyncStageState>) {
    syncStageHub.makeStreamWithCurrent()
  }

  func applyRadioWiFiChanged(radioID: UUID, rebootPending: Bool) {
    radioWiFiRebootPendingHub.mutate { current in
      var next = current
      let changed = rebootPending ? next.insert(radioID).inserted : (next.remove(radioID) != nil)
      return changed ? next : nil
    }
  }

  func isRadioWiFiRebootPending(radioID: UUID) -> Bool {
    radioWiFiRebootPendingHub.current.contains(radioID)
  }

  func radioWiFiRebootPendingUpdates() -> (Set<UUID>, AsyncStream<Set<UUID>>) {
    radioWiFiRebootPendingHub.makeStreamWithCurrent()
  }

  @discardableResult
  func resetSyncStageAfterCancelledErase(for radioID: UUID) -> Bool {
    let isSyncing = if case .syncing = connectionState { true } else { false }
    var didReset = false
    syncStageHub.mutate { current in
      var next = current
      guard next.resetIfCancelledErase(for: radioID, isConnectionSyncing: isSyncing) else {
        return nil
      }
      didReset = true
      return next
    }
    return didReset
  }

  public func watchlistEvents() -> AsyncStream<WatchlistEvent> {
    let rawStream = pushEventHub.makeStream()
    return AsyncStream { continuation in
      let forwardingTask = Task {
        for await event in rawStream {
          if let mapped = Self.mapWatchlistEvent(event) {
            continuation.yield(mapped)
          }
        }
        continuation.finish()
      }
      continuation.onTermination = { _ in
        forwardingTask.cancel()
      }
    }
  }

  func rxLogEntries() -> AsyncStream<RxLogEntryDto> {
    rxLogHub.makeStream()
  }

  public func rxPacketPulses() -> AsyncStream<RxPacketPulse> {
    rxPulseHub.makeStream()
  }

  @discardableResult
  func attachTransportSink(_ handler: @escaping TransportBatchHandler) -> TransportSinkToken {
    transportRelay.attach(handler)
  }

  func detachTransportSink(_ token: TransportSinkToken) {
    transportRelay.detach(token)
  }

  public func nextTraceTag() -> UInt32 {
    core.traceTagCounter.withLock { current in
      let tag = current
      current &+= 1
      if current == 0 {
        current = 1
      }
      return tag
    }
  }

  func currentClock() -> EngineClock {
    EngineClock(monotonic: clock.monotonicMilliseconds(), unix: clock.unixSeconds())
  }

  private static func runWithCancelToken<T>(
    _ token: FfiCancelToken,
    operation: (FfiCancelToken) async throws -> T
  ) async throws -> T {
    if Task.isCancelled {
      token.cancel()
      throw CancellationError()
    }
    do {
      return try await withTaskCancellationHandler {
        if Task.isCancelled {
          token.cancel()
          throw CancellationError()
        }
        return try await operation(token)
      } onCancel: {
        token.cancel()
      }
    } catch FfiError.Cancelled, FfiError.Op(error: .cancelled) {
      throw CancellationError()
    }
  }

  static func withCancelToken<T>(
    _ operation: (FfiCancelToken) async throws -> T
  ) async throws -> T {
    try await runWithCancelToken(FfiCancelToken(), operation: operation)
  }

  func withCancelToken<T>(
    _ operation: (FfiCancelToken) async throws -> T
  ) async throws -> T {
    try await Self.withCancelToken(operation)
  }

  func withBackgroundCancelToken<T>(
    _ operation: (FfiCancelToken) async throws -> T
  ) async throws -> T {
    let work = beginBackgroundWork()
    defer { work.finish() }
    return try await Self.runWithCancelToken(work.ffiCancelToken, operation: operation)
  }

  private func nextReadQueue() -> DispatchQueue {
    let useSecond = core.readLaneToggle.withLock { flag -> Bool in
      let current = flag
      flag.toggle()
      return current
    }
    return useSecond ? readQueues.1 : readQueues.0
  }

  func withBackgroundAssertion<T: Sendable>(
    named name: String,
    _ operation: () async throws -> T
  ) async rethrows -> T {
    guard let acquirer = Self.backgroundAssertionAcquirerBox.withLock({ $0 }) else {
      return try await operation()
    }
    let token = await acquirer(name, self)
    do {
      let result = try await operation()
      await token?.release()
      return result
    } catch {
      await token?.release()
      throw error
    }
  }

  func runRead<T: Sendable>(
    _ body: @escaping @Sendable (Mc1Runtime) throws -> T
  ) async throws -> T {
    try checkOpen()
    return try await withBackgroundAssertion(named: "RustStorageRead") {
      try await Self.runOnQueue(nextReadQueue()) { [self] in
        try withOpenRuntime(body)
      }
    }
  }

  func runCancellableRead<T: Sendable>(
    _ body: @escaping @Sendable (Mc1Runtime, FfiCancelToken) throws -> T
  ) async throws -> T {
    try await withBackgroundAssertion(named: "RustStorageRead") {
      try await withCancelToken { token in
        try await Self.runOnQueue(nextReadQueue()) { [self] in
          if token.isCancelled() {
            throw CancellationError()
          }
          return try withOpenRuntime { runtime in
            try body(runtime, token)
          }
        }
      }
    }
  }

  func runWrite<T: Sendable>(
    _ body: @escaping @Sendable (Mc1Runtime) throws -> T
  ) async throws -> T {
    try checkOpen()
    return try await withBackgroundAssertion(named: "RustStorageWrite") {
      try await Self.runOnQueue(writeQueue) { [self] in
        try withOpenRuntime(body)
      }
    }
  }

  func runCancellableBackup<T: Sendable>(
    _ body: @escaping @Sendable (Mc1Runtime, FfiCancelToken) throws -> T
  ) async throws -> T {
    try await withBackgroundCancelToken { token in
      try await Self.runOnQueue(backupQueue) { [self] in
        if token.isCancelled() {
          throw CancellationError()
        }
        return try withOpenRuntime { runtime in
          try body(runtime, token)
        }
      }
    }
  }

  func runAsyncOp<T: Sendable>(
    _ body: @Sendable (Mc1Runtime, EngineClock) async throws -> T
  ) async throws -> T {
    try checkOpen()
    do {
      return try await body(runtime, currentClock())
    } catch FfiError.Closed {
      if isClosed {
        throw CancellationError()
      }
      throw FfiError.Closed
    }
  }

  func runCancellableAsyncOp<T: Sendable>(
    _ body: @Sendable (Mc1Runtime, EngineClock, FfiCancelToken) async throws -> T
  ) async throws -> T {
    try await withCancelToken { token in
      try await runAsyncOp { runtime, engineClock in
        try await body(runtime, engineClock, token)
      }
    }
  }

  func runRemoteAsyncOp<T: Sendable>(
    _ body: @Sendable (Mc1Runtime, EngineClock, FfiCancelToken) async throws -> T
  ) async throws -> T {
    let admittedGeneration = connectionPhase.activeGeneration
    do {
      return try await runCancellableAsyncOp(body)
    } catch {
      let mapped = RustErrorBridge.mapRemoteNodeError(error)
      // EventObserver updates connectionStateHub synchronously before OpFuture delivery,
      // so a changed generation proves disconnect/switchover aborted an admitted op mid-flight.
      if let admittedGeneration,
         case RemoteNodeError.notConnected = mapped,
         connectionPhase.activeGeneration != admittedGeneration {
        throw CancellationError()
      }
      throw mapped
    }
  }

  func applyPureStoreMutation(_ mutation: PureStoreMutation) async throws {
    try await runWrite { runtime in
      try runtime.applyPureStoreMutation(mutation: mutation)
    }
  }

  func applyEngineMutation(_ mutation: EngineStoreMutation) async throws {
    let mono = clock.monotonicMilliseconds()
    let unix = clock.unixSeconds()
    try await runWrite { runtime in
      try runtime.applyEngineMutation(mutation: mutation, monotonicMs: mono, unixSecs: unix)
    }
  }

  func dispatch(_ action: FfiSessionAction) async throws {
    try await runWrite { [self] runtime in
      try runtime.dispatchSessionAction(action: action, clock: currentClock())
    }
  }

  public func clearWatchlistFailure(radioID: UUID, contactID: UUID) async throws {
    do {
      try await dispatch(
        .clearWatchlistFailure(radioId: RadioId(radioID), contactId: contactID.ffiBytes)
      )
    } catch {
      throw RustErrorBridge.mapContactError(error)
    }
  }

  public func handleDeviceLocked() async {
    guard !isClosed else { return }
    let mono = clock.monotonicMilliseconds()
    let unix = clock.unixSeconds()
    await withCheckedContinuation { continuation in
      protectedDataQueue.async { [self] in
        performDeviceLocked(monotonicMs: mono, unixSecs: unix)
        continuation.resume()
      }
    }
  }

  public func enqueueDeviceLockedNotification() {
    guard !isClosed else { return }
    let mono = clock.monotonicMilliseconds()
    let unix = clock.unixSeconds()
    protectedDataQueue.async { [self] in
      performDeviceLocked(monotonicMs: mono, unixSecs: unix)
    }
  }

  public func notifyProtectedDataAvailable() async {
    guard !isClosed else { return }
    await withCheckedContinuation { continuation in
      protectedDataQueue.async { [self] in
        performProtectedDataAvailable()
        continuation.resume()
      }
    }
  }

  public func enqueueProtectedDataAvailableNotification() {
    guard !isClosed else { return }
    protectedDataQueue.async { [self] in
      performProtectedDataAvailable()
    }
  }

  private func performDeviceLocked(monotonicMs: UInt64, unixSecs: UInt32) {
    guard !isClosed else { return }
    do {
      try runtime.handleDeviceLocked(monotonicMs: monotonicMs, unixSecs: unixSecs)
    } catch FfiError.Closed {
    } catch {
      logger.warning("handleDeviceLocked failed: \(RustErrorBridge.describeError(error))")
    }
  }

  private func performProtectedDataAvailable() {
    guard !isClosed else { return }
    runtime.notifyProtectedDataAvailable()
  }

  public func appWillEnterForeground(
    utcOffsetSeconds: Int32? = Int32(TimeZone.current.secondsFromGMT())
  ) async {
    do {
      try await runWrite { [self] runtime in
        try runtime.appWillEnterForeground(utcOffsetSecs: utcOffsetSeconds, clock: currentClock())
      }
    } catch FfiError.Closed, FfiError.DeviceLocked {
    } catch {
      logger.warning("appWillEnterForeground failed: \(RustErrorBridge.describeError(error))")
    }
  }

  public func drainReadersAndCheckpointBeforeSuspend(
    timeoutMilliseconds: UInt32 = RustRuntimeHost.defaultBackgroundCheckpointTimeoutMs
  ) async throws -> BackgroundCheckpointSummary {
    do {
      try checkOpen()
      let mono = clock.monotonicMilliseconds()
      let unix = clock.unixSeconds()
      let report = try await Self.runOnQueue(lifecycleQueue) { [self] in
        try withOpenRuntime { runtime in
          try runtime.prepareForBackground(
            timeoutMs: timeoutMilliseconds,
            monotonicMs: mono,
            unixSecs: unix
          )
        }
      }
      return BackgroundCheckpointSummary(
        busy: report.busy,
        logFrames: report.logFrames,
        checkpointedFrames: report.checkpointedFrames
      )
    } catch {
      throw RustErrorBridge.mapRuntimeError(error)
    }
  }

  public func beginBackgroundWork() -> BackgroundWorkToken {
    let ffiToken = FfiCancelToken()
    if isClosed {
      ffiToken.cancel()
    }
    let id = backgroundRegistry.register(ffiToken)
    return BackgroundWorkToken(id: id, ffiCancelToken: ffiToken) { [backgroundRegistry] finishedID in
      backgroundRegistry.unregister(finishedID)
    }
  }

  public func cancelBackgroundWork() {
    backgroundRegistry.cancelAll()
    guard !isClosed else { return }
    do {
      try runtime.cancelBackgroundWork()
    } catch FfiError.Closed {
    } catch {
      logger.warning("cancelBackgroundWork failed: \(RustErrorBridge.describeError(error))")
    }
  }

  /// Cancels background work and waits for in-flight storage and lifecycle queues to quiesce
  /// within `timeoutMilliseconds` so iOS does not suspend the process while SQLite holds locks.
  public func drainInFlightWorkForSuspension(
    timeoutMilliseconds: UInt32 = RustRuntimeHost.defaultSuspensionDrainTimeoutMs
  ) async {
    cancelBackgroundWork()
    guard !isClosed else { return }

    let startedAt = ContinuousClock.now
    let budget = Duration.milliseconds(Int(timeoutMilliseconds))
    let drainedBeforeTimeout = await waitForQueuesToQuiesce(timeoutMilliseconds: timeoutMilliseconds)
    guard drainedBeforeTimeout, !isClosed else { return }

    let elapsed = startedAt.duration(to: ContinuousClock.now)
    let remaining = budget - elapsed
    let remainingMs = Int64(remaining.components.seconds) * 1000
      + remaining.components.attoseconds / 1_000_000_000_000_000
    guard remainingMs >= 50 else { return }

    let checkpointTimeout = UInt32(min(remainingMs, Int64(Self.defaultBackgroundCheckpointTimeoutMs)))
    _ = try? await drainReadersAndCheckpointBeforeSuspend(timeoutMilliseconds: checkpointTimeout)
  }

  private func waitForQueuesToQuiesce(timeoutMilliseconds: UInt32) async -> Bool {
    await withCheckedContinuation { continuation in
      let resumed = Mutex(false)
      let finish: @Sendable (Bool) -> Void = { drained in
        let shouldResume = resumed.withLock { already -> Bool in
          guard !already else { return false }
          already = true
          return true
        }
        if shouldResume {
          continuation.resume(returning: drained)
        }
      }

      let group = DispatchGroup()
      for queue in [writeQueue, readQueues.0, readQueues.1, backupQueue, protectedDataQueue] {
        group.enter()
        queue.async {
          group.leave()
        }
      }
      group.enter()
      lifecycleQueue.async(flags: .barrier) {
        group.leave()
      }

      let timeoutWork = DispatchWorkItem {
        finish(false)
      }
      let notifyQueue = DispatchQueue.global(qos: .userInitiated)
      notifyQueue.asyncAfter(deadline: .now() + .milliseconds(Int(timeoutMilliseconds)), execute: timeoutWork)
      group.notify(queue: notifyQueue) {
        timeoutWork.cancel()
        finish(true)
      }
    }
  }

  public func cancelBackgroundWorkAndWait() async {
    backgroundRegistry.cancelAll()
    guard !isClosed else { return }
    await runOnLifecycleQueue { [self] in
      guard !isClosed else { return }
      do {
        try runtime.cancelBackgroundWork()
      } catch FfiError.Closed {
      } catch {
        logger.warning("cancelBackgroundWork failed: \(RustErrorBridge.describeError(error))")
      }
    }
  }

  public static func diagnosticsLogSnapshot() -> [String] {
    MC1FFIBindings.diagnosticsLogSnapshot()
  }

  public func clearDiagnosticsLogRing() {
    guard !isClosed else { return }
    runtime.clearDiagnosticsLogRing()
  }

  public func shutdown() {
    let wasOpen = core.closedFlag.withLock { closed -> Bool in
      guard !closed else { return false }
      closed = true
      return true
    }
    guard wasOpen else { return }
    let clients = core.domainClientsBox.withLock { current -> DomainClients? in
      let existing = current
      current = nil
      return existing
    }
    clients?.shutdown()
    backgroundRegistry.cancelAll()
    connectionStateHub.close(finalValue: .disconnected(generation: nil, reason: .localDisconnect))
    syncStageHub.close(finalValue: SyncStageState())
    radioWiFiRebootPendingHub.close(finalValue: [])
    transportRelay.close()
    pushEventHub.close()
    rxLogHub.close()
    rxPulseHub.close()
    dirtyEpochHub.close()
    invalidationHub.close()
    runtime.shutdown()
  }

  private func checkOpen() throws {
    if isClosed {
      throw FfiError.Closed
    }
  }

  private func withOpenRuntime<T>(_ body: (Mc1Runtime) throws -> T) throws -> T {
    try checkOpen()
    return try body(runtime)
  }

  private static func runOnQueue<T: Sendable>(
    _ queue: DispatchQueue,
    _ work: @escaping @Sendable () throws -> T
  ) async throws -> T {
    try await withCheckedThrowingContinuation { continuation in
      queue.async {
        do {
          try continuation.resume(returning: work())
        } catch {
          continuation.resume(throwing: error)
        }
      }
    }
  }

  private func runOnLifecycleQueue(_ work: @escaping @Sendable () -> Void) async {
    await withCheckedContinuation { continuation in
      lifecycleQueue.async {
        work()
        continuation.resume()
      }
    }
  }

  private static func mapWatchlistEvent(_ event: PushEvent) -> WatchlistEvent? {
    switch event {
    case let .watchlistRefreshStarted(radioID, total):
      return .refreshStarted(radioID: radioID.uuid, total: Int(total))
    case let .watchlistPhaseChanged(radioID, rawContactID, ffiPhase):
      guard let contactID = UUID(ffiBytes: rawContactID) else { return nil }
      let phase: WatchlistPhase = switch ffiPhase {
      case .checkingStatus: .checkingStatus
      case .loggingInDirect: .loggingInDirect
      case .fetchingStatus: .fetchingStatus
      case .fetchingFirmware: .fetchingFirmware
      case .fetchingTelemetry: .fetchingTelemetry
      }
      return .phaseChanged(radioID: radioID.uuid, contactID: contactID, phase: phase)
    case let .watchlistTargetCompleted(radioID, rawContactID, ffiOutcome, completed, total):
      guard let contactID = UUID(ffiBytes: rawContactID) else { return nil }
      let outcome: WatchlistTargetOutcome = switch ffiOutcome {
      case .succeeded:
        .succeeded
      case let .partial(missing):
        switch missing {
        case .battery: .partial(.battery)
        case .firmware: .partial(.firmware)
        }
      case let .failed(kind):
        switch kind {
        case .noReply: .failed(.noReply)
        case .deviceLocked: .failed(.deviceLocked)
        case .other: .failed(.other)
        }
      case .cancelled:
        .cancelled
      }
      return .targetCompleted(
        radioID: radioID.uuid,
        contactID: contactID,
        outcome: outcome,
        completed: Int(completed),
        total: Int(total)
      )
    case let .watchlistFailuresUpdated(radioID, entries):
      return .failuresUpdated(radioID: radioID.uuid, failures: entries.compactMap(RustWatchlistFailure.init(ffi:)))
    case let .watchlistRefreshFinished(radioID, cancelled, completed, total):
      return .refreshFinished(radioID: radioID.uuid, cancelled: cancelled, completed: Int(completed), total: Int(total))
    default:
      return nil
    }
  }
}

private final class BackgroundWorkRegistry: Sendable {
  private struct State: Sendable {
    var nextID: UInt64 = 1
    var tokens: [UInt64: FfiCancelToken] = [:]
  }

  private let state = Mutex(State())

  func register(_ token: FfiCancelToken) -> UInt64 {
    state.withLock { state in
      let id = state.nextID
      state.nextID &+= 1
      state.tokens[id] = token
      return id
    }
  }

  func unregister(_ id: UInt64) {
    _ = state.withLock { $0.tokens.removeValue(forKey: id) }
  }

  func cancelAll() {
    let active = state.withLock { state -> [FfiCancelToken] in
      let values = Array(state.tokens.values)
      state.tokens.removeAll()
      return values
    }
    for token in active {
      token.cancel()
    }
  }
}

private final class TransportRelay: Sendable {
  private struct BufferedBatch: Sendable {
    let directives: [TransportDirective]
    let deadlineUpdate: FfiDeadlineUpdate
  }

  private struct State: Sendable {
    var nextTokenID: UInt64 = 1
    var activeSink: (token: RustRuntimeHost.TransportSinkToken, handler: RustRuntimeHost.TransportBatchHandler)?
    var pending: [BufferedBatch] = []
    var closed = false
  }

  private let state = Mutex(State())

  func attach(_ handler: @escaping RustRuntimeHost.TransportBatchHandler) -> RustRuntimeHost.TransportSinkToken {
    let (token, buffered) = state.withLock { state -> (RustRuntimeHost.TransportSinkToken, [BufferedBatch]) in
      let token = RustRuntimeHost.TransportSinkToken(id: state.nextTokenID)
      state.nextTokenID &+= 1
      guard !state.closed else { return (token, []) }
      state.activeSink = (token, handler)
      let buffered = state.pending
      state.pending.removeAll()
      return (token, buffered)
    }
    for batch in buffered {
      handler(batch.directives, batch.deadlineUpdate)
    }
    return token
  }

  func detach(_ token: RustRuntimeHost.TransportSinkToken) {
    state.withLock { state in
      if state.activeSink?.token == token {
        state.activeSink = nil
      }
    }
  }

  func dispatch(directives: [TransportDirective], deadlineUpdate: FfiDeadlineUpdate) {
    if directives.isEmpty, case .unchanged = deadlineUpdate {
      return
    }
    let handler = state.withLock { state -> RustRuntimeHost.TransportBatchHandler? in
      guard !state.closed else { return nil }
      if let active = state.activeSink {
        return active.handler
      }
      state.pending.append(BufferedBatch(directives: directives, deadlineUpdate: deadlineUpdate))
      return nil
    }
    handler?(directives, deadlineUpdate)
  }

  func close() {
    state.withLock { state in
      state.closed = true
      state.activeSink = nil
      state.pending.removeAll()
    }
  }
}

final class StreamBroadcastHub<Element: Sendable>: Sendable {
  private struct State: Sendable {
    var nextID: UInt64 = 1
    var continuations: [UInt64: AsyncStream<Element>.Continuation] = [:]
    var onActiveSubscribersChanged: (@Sendable (Bool) -> Void)?
    var closed = false
  }

  private let bufferingPolicy: AsyncStream<Element>.Continuation.BufferingPolicy
  private let state = Mutex(State())

  init(bufferingPolicy: AsyncStream<Element>.Continuation.BufferingPolicy) {
    self.bufferingPolicy = bufferingPolicy
  }

  deinit {
    close()
  }

  func setActiveSubscribersChangedObserver(_ observer: (@Sendable (Bool) -> Void)?) {
    state.withLock { current in
      guard !current.closed else { return }
      current.onActiveSubscribersChanged = observer
      if !current.continuations.isEmpty {
        observer?(true)
      }
    }
  }

  func makeStream(scopedTo token: CancellationToken? = nil) -> AsyncStream<Element> {
    if let token, token.isCancelled {
      return AsyncStream { $0.finish() }
    }
    let (stream, continuation) = AsyncStream.makeStream(of: Element.self, bufferingPolicy: bufferingPolicy)
    let registeredID = state.withLock { current -> UInt64? in
      guard !current.closed else { return nil }
      let wasEmpty = current.continuations.isEmpty
      let id = current.nextID
      current.nextID &+= 1
      current.continuations[id] = continuation
      // Invoke synchronously under the registration mutex so upstream streaming toggles
      // cannot race past a 0 <-> 1 subscriber transition.
      if wasEmpty {
        current.onActiveSubscribersChanged?(true)
      }
      return id
    }
    guard let registeredID else {
      continuation.finish()
      return stream
    }
    let cancelHandlerID = token?.registerOnCancel { [weak self] in
      self?.removeAndFinishSubscriber(id: registeredID)
    }
    continuation.onTermination = { [weak self, weak token] _ in
      if let cancelHandlerID {
        token?.unregisterOnCancel(cancelHandlerID)
      }
      self?.removeSubscriber(id: registeredID)
    }
    return stream
  }

  private func removeSubscriber(id: UInt64) {
    state.withLock { current in
      guard current.continuations.removeValue(forKey: id) != nil else { return }
      if current.continuations.isEmpty {
        current.onActiveSubscribersChanged?(false)
      }
    }
  }

  private func removeAndFinishSubscriber(id: UInt64) {
    let removed = state.withLock { current -> AsyncStream<Element>.Continuation? in
      guard let continuation = current.continuations.removeValue(forKey: id) else { return nil }
      if current.continuations.isEmpty {
        current.onActiveSubscribersChanged?(false)
      }
      return continuation
    }
    removed?.finish()
  }

  @discardableResult
  func publish(_ element: Element) -> Bool {
    let continuations = state.withLock { current -> [AsyncStream<Element>.Continuation] in
      guard !current.closed, !current.continuations.isEmpty else { return [] }
      return Array(current.continuations.values)
    }
    var didDropOldest = false
    for continuation in continuations {
      if case .dropped = continuation.yield(element) {
        didDropOldest = true
      }
    }
    return didDropOldest
  }

  func close() {
    let active = state.withLock { current -> [AsyncStream<Element>.Continuation] in
      guard !current.closed else { return [] }
      current.closed = true
      let hadSubscribers = !current.continuations.isEmpty
      let all = Array(current.continuations.values)
      current.continuations.removeAll()
      if hadSubscribers {
        current.onActiveSubscribersChanged?(false)
      }
      current.onActiveSubscribersChanged = nil
      return all
    }
    for continuation in active {
      continuation.finish()
    }
  }
}

private final class PushEventBroadcastHub: Sendable {
  private struct State: Sendable {
    var nextID: UInt64 = 1
    var continuations: [UInt64: AsyncStream<PushEvent>.Continuation] = [:]
    var closed = false
  }

  private let bufferingPolicy: AsyncStream<PushEvent>.Continuation.BufferingPolicy
  private let state = Mutex(State())

  init(bufferingPolicy: AsyncStream<PushEvent>.Continuation.BufferingPolicy) {
    self.bufferingPolicy = bufferingPolicy
  }

  deinit {
    close()
  }

  func makeStream() -> AsyncStream<PushEvent> {
    let (stream, continuation) = AsyncStream.makeStream(of: PushEvent.self, bufferingPolicy: bufferingPolicy)
    let registeredID = state.withLock { current -> UInt64? in
      guard !current.closed else { return nil }
      let id = current.nextID
      current.nextID &+= 1
      current.continuations[id] = continuation
      return id
    }
    guard let registeredID else {
      continuation.finish()
      return stream
    }
    continuation.onTermination = { [weak self] _ in
      _ = self?.state.withLock { $0.continuations.removeValue(forKey: registeredID) }
    }
    return stream
  }

  func snapshotTargets() -> [UInt64] {
    state.withLock { current in
      guard !current.closed, !current.continuations.isEmpty else { return [] }
      return Array(current.continuations.keys)
    }
  }

  @discardableResult
  func publish(
    _ elements: [PushEvent],
    to targetIDs: [UInt64],
    dirtyScopesBits: (PushEvent) -> UInt8
  ) -> UInt8 {
    guard !targetIDs.isEmpty, !elements.isEmpty else { return 0 }
    let continuations = state.withLock { current -> [AsyncStream<PushEvent>.Continuation] in
      guard !current.closed else { return [] }
      return targetIDs.compactMap { current.continuations[$0] }
    }
    var droppedBits: UInt8 = 0
    for continuation in continuations {
      for element in elements {
        if case .dropped = continuation.yield(element) {
          droppedBits |= dirtyScopesBits(element)
        }
      }
    }
    return droppedBits
  }

  func close() {
    let active = state.withLock { current -> [AsyncStream<PushEvent>.Continuation] in
      guard !current.closed else { return [] }
      current.closed = true
      let all = Array(current.continuations.values)
      current.continuations.removeAll()
      return all
    }
    for continuation in active {
      continuation.finish()
    }
  }
}

final class ReplayStreamHub<Element: Sendable>: Sendable {
  private struct State: Sendable {
    var current: Element
    var nextID: UInt64 = 1
    var continuations: [UInt64: AsyncStream<Element>.Continuation] = [:]
    var transitionObserver: (@Sendable (Element) -> Void)?
    var closed = false
  }

  private let bufferingPolicy: AsyncStream<Element>.Continuation.BufferingPolicy
  private let state: Mutex<State>

  init(initial: Element, bufferingPolicy: AsyncStream<Element>.Continuation.BufferingPolicy) {
    self.bufferingPolicy = bufferingPolicy
    state = Mutex(State(current: initial))
  }

  deinit {
    close()
  }

  var current: Element {
    state.withLock { $0.current }
  }

  func setTransitionObserver(_ observer: (@Sendable (Element) -> Void)?) {
    state.withLock { $0.transitionObserver = observer }
  }

  func makeStream() -> AsyncStream<Element> {
    let (stream, continuation) = AsyncStream.makeStream(of: Element.self, bufferingPolicy: bufferingPolicy)
    let registeredID = state.withLock { current -> UInt64? in
      continuation.yield(current.current)
      guard !current.closed else { return nil }
      let id = current.nextID
      current.nextID &+= 1
      current.continuations[id] = continuation
      return id
    }
    guard let registeredID else {
      continuation.finish()
      return stream
    }
    continuation.onTermination = { [weak self] _ in
      _ = self?.state.withLock { $0.continuations.removeValue(forKey: registeredID) }
    }
    return stream
  }

  func makeStreamWithCurrent() -> (Element, AsyncStream<Element>) {
    let (stream, continuation) = AsyncStream.makeStream(of: Element.self, bufferingPolicy: bufferingPolicy)
    let (snapshot, registeredID) = state.withLock { current -> (Element, UInt64?) in
      guard !current.closed else { return (current.current, nil) }
      let id = current.nextID
      current.nextID &+= 1
      current.continuations[id] = continuation
      return (current.current, id)
    }
    guard let registeredID else {
      continuation.finish()
      return (snapshot, stream)
    }
    continuation.onTermination = { [weak self] _ in
      _ = self?.state.withLock { $0.continuations.removeValue(forKey: registeredID) }
    }
    return (snapshot, stream)
  }

  @discardableResult
  func update(_ newValue: Element) -> Bool {
    let (continuations, observer) = state.withLock { current -> ([AsyncStream<Element>.Continuation], (@Sendable (Element) -> Void)?) in
      guard !current.closed else { return ([], nil) }
      current.current = newValue
      return (Array(current.continuations.values), current.transitionObserver)
    }
    observer?(newValue)
    var didDrop = false
    for continuation in continuations {
      if case .dropped = continuation.yield(newValue) {
        didDrop = true
      }
    }
    return didDrop
  }

  @discardableResult
  func mutate(_ transform: (Element) -> Element?) -> Bool {
    let snapshot = state.withLock { current -> (Element, [AsyncStream<Element>.Continuation])? in
      guard !current.closed, let next = transform(current.current) else { return nil }
      current.current = next
      return (next, Array(current.continuations.values))
    }
    guard let (next, continuations) = snapshot else { return false }
    var didDrop = false
    for continuation in continuations {
      if case .dropped = continuation.yield(next) {
        didDrop = true
      }
    }
    return didDrop
  }

  func close(finalValue: Element? = nil) {
    let active = state.withLock { current -> [AsyncStream<Element>.Continuation] in
      guard !current.closed else { return [] }
      current.closed = true
      if let finalValue {
        current.current = finalValue
      }
      current.transitionObserver = nil
      let all = Array(current.continuations.values)
      current.continuations.removeAll()
      return all
    }
    for continuation in active {
      if let finalValue {
        continuation.yield(finalValue)
      }
      continuation.finish()
    }
  }
}

private final class EventObserver: Mc1EventObserver, Sendable {
  private let transportRelay: TransportRelay
  private let pushEventHub: PushEventBroadcastHub
  private let syncStageHub: ReplayStreamHub<SyncStageState>
  private let radioWiFiRebootPendingHub: ReplayStreamHub<Set<UUID>>
  private let rxLogHub: StreamBroadcastHub<RxLogEntryDto>
  private let rxPulseHub: StreamBroadcastHub<RxPacketPulse>
  private let connectionStateHub: ReplayStreamHub<EngineConnectionState>
  private let dirtyEpochHub: ReplayStreamHub<RustRuntimeHost.DirtyScopeEpochs>
  private let invalidationHub: StreamBroadcastHub<RustRuntimeHost.InvalidationBatch>

  init(
    transportRelay: TransportRelay,
    pushEventHub: PushEventBroadcastHub,
    syncStageHub: ReplayStreamHub<SyncStageState>,
    radioWiFiRebootPendingHub: ReplayStreamHub<Set<UUID>>,
    rxLogHub: StreamBroadcastHub<RxLogEntryDto>,
    rxPulseHub: StreamBroadcastHub<RxPacketPulse>,
    connectionStateHub: ReplayStreamHub<EngineConnectionState>,
    dirtyEpochHub: ReplayStreamHub<RustRuntimeHost.DirtyScopeEpochs>,
    invalidationHub: StreamBroadcastHub<RustRuntimeHost.InvalidationBatch>
  ) {
    self.transportRelay = transportRelay
    self.pushEventHub = pushEventHub
    self.syncStageHub = syncStageHub
    self.radioWiFiRebootPendingHub = radioWiFiRebootPendingHub
    self.rxLogHub = rxLogHub
    self.rxPulseHub = rxPulseHub
    self.connectionStateHub = connectionStateHub
    self.dirtyEpochHub = dirtyEpochHub
    self.invalidationHub = invalidationHub
  }

  func onEvents(batch: FfiEventBatch) {
    transportRelay.dispatch(directives: batch.transportControl, deadlineUpdate: batch.deadlineUpdate)
    // Snapshot PushEvent subscribers before publishing connection-state or dirty-epoch transitions
    // so waiters woken by a transition never receive events from that same FfiEventBatch.
    let pushTargets = pushEventHub.snapshotTargets()
    var activeRadioID = connectionStateHub.current.radioIDOrNil
    var dirtyBits = batch.scopedInvalidations.reduce(batch.droppedDirtyScopesBits) {
      $0 | $1.dirtyScopesBits
    }
    var droppedDirtyBits = batch.droppedDirtyScopesBits
    var extraDroppedByRadio: [UUID?: UInt8] = [:]
    var nonRxEvents: [PushEvent] = []
    nonRxEvents.reserveCapacity(batch.events.count)
    var stateTransitions: [EngineConnectionState] = []

    let recordLocalDrop: (UUID?, UInt8) -> Void = { radioID, bits in
      guard bits != 0 else { return }
      dirtyBits |= bits
      droppedDirtyBits |= bits
      extraDroppedByRadio[radioID, default: 0] |= bits
    }

    for ffiPulse in batch.rxPulses {
      if let pulse = RxPacketPulse(ffi: ffiPulse), rxPulseHub.publish(pulse) {
        recordLocalDrop(pulse.radioID, RustRuntimeHost.DirtyScope.rxLog.rawValue)
      }
    }
    for entry in batch.rxLogEntries {
      if rxLogHub.publish(entry) {
        recordLocalDrop(UUID(ffiBytes: entry.radioId), RustRuntimeHost.DirtyScope.rxLog.rawValue)
      }
    }

    for event in batch.events {
      if case let .connectionStateChanged(state) = event {
        activeRadioID = state.radioIDOrNil
        stateTransitions.append(state)
      }
      if case let .radioWiFiChanged(radioID, rebootPending) = event {
        let didDrop = radioWiFiRebootPendingHub.mutate { current in
          var next = current
          let changed = rebootPending ? next.insert(radioID.uuid).inserted : (next.remove(radioID.uuid) != nil)
          return changed ? next : nil
        }
        if didDrop {
          let wifiScopeBits = RustRuntimeHost.DirtyScope([.devices, .settings]).rawValue
          recordLocalDrop(radioID.uuid, wifiScopeBits)
        }
      }
      let syncDropped = syncStageHub.mutate { current in
        var next = current
        return next.apply(event, activeRadioID: activeRadioID) ? next : nil
      }
      if syncDropped {
        recordLocalDrop(activeRadioID, Self.dirtyScopesBits(for: event))
      }
      if case let .rxLogEntryRecorded(entry) = event {
        if rxLogHub.publish(entry) {
          recordLocalDrop(UUID(ffiBytes: entry.radioId), RustRuntimeHost.DirtyScope.rxLog.rawValue)
        }
      } else {
        nonRxEvents.append(event)
      }
    }

    for state in stateTransitions {
      if connectionStateHub.update(state) {
        recordLocalDrop(state.radioIDOrNil, RustRuntimeHost.DirtyScope.devices.rawValue)
      }
    }
    if dirtyBits != 0 {
      dirtyEpochHub.mutate { current in
        let next = current.bumping(dirtyBits)
        return next != current ? next : nil
      }
    }
    if !nonRxEvents.isEmpty {
      let droppedPushBits = pushEventHub.publish(
        nonRxEvents,
        to: pushTargets,
        dirtyScopesBits: Self.dirtyScopesBits(for:)
      )
      if droppedPushBits != 0 {
        recordLocalDrop(activeRadioID, droppedPushBits)
        dirtyEpochHub.mutate { current in
          let next = current.bumping(droppedPushBits)
          return next != current ? next : nil
        }
      }
    }

    var scopedMap: [UUID?: UInt8] = [:]
    var scopedOrder: [UUID?] = []
    for item in batch.scopedInvalidations {
      let key = item.radioId?.uuid
      if scopedMap[key] == nil {
        scopedOrder.append(key)
      }
      scopedMap[key, default: 0] |= item.dirtyScopesBits
    }
    for (radioID, bits) in extraDroppedByRadio where bits != 0 {
      if scopedMap[radioID] == nil {
        scopedOrder.append(radioID)
      }
      scopedMap[radioID, default: 0] |= bits
    }
    let scopedInvalidations: [RustRuntimeHost.ScopedInvalidation] = scopedOrder.compactMap { key in
      guard let bits = scopedMap[key], bits != 0 else { return nil }
      return RustRuntimeHost.ScopedInvalidation(radioID: key, dirtyScopesBits: bits)
    }
    let changedConversations = batch.changedConversations.compactMap(
      RustRuntimeHost.ChangedConversationKey.init(ffi:)
    )
    let invalidationBatch = RustRuntimeHost.InvalidationBatch(
      dirtyScopesBits: dirtyBits,
      droppedDirtyScopesBits: droppedDirtyBits,
      scopedInvalidations: scopedInvalidations,
      changedConversations: changedConversations,
      changedConversationsOverflowed: batch.changedConversationsOverflowed
    )
    if !invalidationBatch.isEmpty {
      invalidationHub.publish(invalidationBatch)
    }
  }

  private static func dirtyScopesBits(for event: PushEvent) -> UInt8 {
    switch event {
    case .syncCompleted:
      return RustRuntimeHost.DirtyScope([.messages, .contacts, .channels, .devices]).rawValue
    case .newContactDiscovered, .routingChanged, .contactAdvertisementApplied:
      return RustRuntimeHost.DirtyScope.contacts.rawValue
    case .identityImportSucceeded, .radioWiFiChanged:
      return RustRuntimeHost.DirtyScope([.devices, .settings]).rawValue
    case .channelSlotOccupantsChanged:
      return RustRuntimeHost.DirtyScope([.messages, .channels, .settings]).rawValue
    case .radioEraseDeferred:
      return RustRuntimeHost.DirtyScope.all.rawValue
    case .orphanDirectMessagesAdopted:
      return RustRuntimeHost.DirtyScope([.messages, .contacts]).rawValue
    case .contactsDeleted:
      return RustRuntimeHost.DirtyScope([.messages, .contacts, .watchlist, .rooms, .settings]).rawValue
    case let .inboundMessageCommitted(_, _, contactId, channelId, _),
         let .reactionStatusResolved(_, _, _, _, _, contactId, channelId),
         let .reactionDeleted(_, _, _, _, contactId, channelId):
      var scopes: RustRuntimeHost.DirtyScope = .messages
      if contactId != nil {
        scopes.insert(.contacts)
      }
      if channelId != nil {
        scopes.insert(.channels)
      }
      return scopes.rawValue
    case .reactionCommitted, .messagesRegionUpdated, .heardRepeatRecorded,
         .messageStatusResolved, .messageRetrying, .messageResent:
      return RustRuntimeHost.DirtyScope.messages.rawValue
    case .roomMessageCommitted, .roomMessageStatusUpdated,
         .roomConnectionRecovered, .roomMembershipUpdated:
      return RustRuntimeHost.DirtyScope.rooms.rawValue
    case .remoteAdminTargetUpdated, .remoteAdminTargetRemoved:
      return RustRuntimeHost.DirtyScope([.rooms, .watchlist, .settings]).rawValue
    case .watchlistRefreshStarted, .watchlistFailuresUpdated, .watchlistRefreshFinished:
      return RustRuntimeHost.DirtyScope.watchlist.rawValue
    case .watchlistTargetCompleted:
      return RustRuntimeHost.DirtyScope([.contacts, .watchlist]).rawValue
    case .rxLogEntryRecorded:
      return RustRuntimeHost.DirtyScope.rxLog.rawValue
    case .roomMembershipRemoved:
      return RustRuntimeHost.DirtyScope([.rooms, .settings]).rawValue
    case .connectionStateChanged, .identityImportFailed, .syncActivityStarted,
         .syncActivityEnded, .syncExhausted, .nodeStorageFullChanged,
         .inboundCliResponse, .watchlistPhaseChanged, .traceSnrObserved,
         .meshBattery, .meshTraceData, .meshDiscoverResponse:
      return 0
    }
  }
}
