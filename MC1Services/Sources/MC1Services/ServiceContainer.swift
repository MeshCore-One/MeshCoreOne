import Foundation
internal import MC1FFIBindings
import Synchronization

/// Owns the service graph for one connection; retirement joins `tearDown()` before replacement.
/// `ConnectionManager` injects its process-lifetime `RustDataStore` so reconnects share one store.
@Observable
@MainActor
public final class ServiceContainer {
  private static let snapshotRetentionYears = -1

  // MARK: - Core Infrastructure

  public let host: RustRuntimeHost
  public let radioID: UUID
  public let connectionGeneration: UInt64

  public let dataStore: PersistenceStore
  let cancellationToken = CancellationToken()

  public let inlineImageDimensionsStore: InlineImageDimensionsStore

  // MARK: - Independent Services

  public let notificationService: NotificationService

  // MARK: - Core Services

  public let contactService: ContactService
  public let messageService: MessageService
  public let channelService: ChannelService
  public let settingsService: SettingsService
  public let deviceService: DeviceService
  public let advertisementService: AdvertisementService
  public let binaryProtocolService: BinaryProtocolService
  public let rxLogService: RxLogService
  public let heardRepeatsService: HeardRepeatsService
  public let debugLogBuffer: DebugLogBuffer
  public let nodeConfigService: NodeConfigService

  // MARK: - Remote Node Services

  public let remoteNodeService: RemoteNodeService
  public let repeaterAdminService: RemoteAdminService
  public let roomAdminService: RemoteAdminService
  public let roomServerService: RoomServerService

  // MARK: - Sync Coordination

  public let syncCoordinator: SyncCoordinator

  // MARK: - Notification Actions

  public let notificationActionHandler: NotificationActionHandler

  // MARK: - State

  private enum EventMonitoringState {
    case stopped
    case starting
    case active
    case stopping
  }

  private static let discoverBufferCapacity = 128

  private var eventMonitoringState: EventMonitoringState = .stopped
  private var eventMonitoringStartTask: Task<Void, Never>?
  private var eventMonitoringStopTask: Task<Void, Never>?
  private var tearDownTask: Task<Void, Never>?
  private var activeConversationSyncTask: Task<Void, Never>?
  private var pushRouterTask: Task<Void, Never>?
  private let discoverHub = StreamBroadcastHub<DiscoverResponse>(
    bufferingPolicy: .bufferingNewest(ServiceContainer.discoverBufferCapacity)
  )

  public var isAcceptingRuntimeWork: Bool {
    cancellationToken.isActive && !host.isClosed
  }

  var isEventMonitoringActive: Bool {
    eventMonitoringState == .starting || eventMonitoringState == .active
  }

  // MARK: - Initialization

  public init(
    host: RustRuntimeHost,
    dataStore: PersistenceStore? = nil,
    radioID: UUID,
    connectionGeneration: UInt64 = 0,
    notificationService suppliedNotificationService: NotificationService? = nil,
    assignSharedDebugLogBuffer: Bool = true
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    let pushStream = host.pushEvents()

    self.host = host
    self.radioID = radioID
    self.connectionGeneration = connectionGeneration
    self.dataStore = resolvedStore
    inlineImageDimensionsStore = InlineImageDimensionsStore()

    let resolvedNotificationService = suppliedNotificationService ?? NotificationService()
    notificationService = resolvedNotificationService
    let resolvedSyncCoordinator = SyncCoordinator(
      host: host,
      dataStore: resolvedStore,
      radioID: radioID,
      notificationService: resolvedNotificationService,
      cancellationToken: cancellationToken,
      autoMonitorPushEvents: false
    )
    resolvedNotificationService.isSuppressingNotifications = resolvedSyncCoordinator.initialSyncStage != .idle
    syncCoordinator = resolvedSyncCoordinator

    let resolvedHeardRepeatsService = HeardRepeatsService()
    heardRepeatsService = resolvedHeardRepeatsService
    let resolvedRxLogService = RxLogService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore
    )
    rxLogService = resolvedRxLogService
    let resolvedRemoteNodeService = RemoteNodeService(
      host: host,
      dataStore: resolvedStore
    )
    remoteNodeService = resolvedRemoteNodeService
    let resolvedContactService = ContactService(
      host: host,
      dataStore: resolvedStore,
      syncCoordinator: resolvedSyncCoordinator
    )
    contactService = resolvedContactService
    let resolvedMessageService = MessageService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore
    )
    messageService = resolvedMessageService
    let resolvedChannelService = ChannelService(
      host: host,
      dataStore: resolvedStore
    )
    channelService = resolvedChannelService
    let resolvedSettingsService = SettingsService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore,
      cancellationToken: cancellationToken
    )
    settingsService = resolvedSettingsService
    deviceService = DeviceService(dataStore: resolvedStore, radioID: radioID)
    let resolvedAdvertisementService = AdvertisementService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore,
      notificationService: resolvedNotificationService
    )
    advertisementService = resolvedAdvertisementService
    binaryProtocolService = BinaryProtocolService(host: host, radioID: radioID)
    let resolvedDebugLogBuffer = DebugLogBuffer(dataStore: resolvedStore)
    debugLogBuffer = resolvedDebugLogBuffer
    if assignSharedDebugLogBuffer {
      DebugLogBuffer.shared = resolvedDebugLogBuffer
    }
    nodeConfigService = NodeConfigService(host: host, cancellationToken: cancellationToken)

    let resolvedRepeaterAdminService = RemoteAdminService(
      host: host,
      remoteNodeService: resolvedRemoteNodeService,
      dataStore: resolvedStore,
      radioID: radioID,
      role: .repeater
    )
    repeaterAdminService = resolvedRepeaterAdminService
    let resolvedRoomAdminService = RemoteAdminService(
      host: host,
      remoteNodeService: resolvedRemoteNodeService,
      dataStore: resolvedStore,
      radioID: radioID,
      role: .roomServer
    )
    roomAdminService = resolvedRoomAdminService
    let resolvedRoomServerService = RoomServerService(
      host: host,
      dataStore: resolvedStore,
      radioID: radioID
    )
    roomServerService = resolvedRoomServerService

    notificationActionHandler = NotificationActionHandler(
      dataStore: resolvedStore,
      messageService: resolvedMessageService,
      notificationService: resolvedNotificationService,
      syncCoordinator: resolvedSyncCoordinator
    )

    let routerTargets = PushRouterTargets(
      connectionGeneration: connectionGeneration,
      discoverHub: discoverHub,
      syncCoordinator: resolvedSyncCoordinator,
      advertisementService: resolvedAdvertisementService,
      contactService: resolvedContactService,
      channelService: resolvedChannelService,
      messageService: resolvedMessageService,
      rxLogService: resolvedRxLogService,
      heardRepeatsService: resolvedHeardRepeatsService,
      remoteNodeService: resolvedRemoteNodeService,
      roomServerService: resolvedRoomServerService
    )
    pushRouterTask = Self.startPushEventRouter(pushStream: pushStream, targets: routerTargets)

    resolvedNotificationService.onActiveConversationChanged = { [weak self] contactID, channelID, channelRadioID in
      guard let self, isAcceptingRuntimeWork, host.connectionState.radioIDOrNil == self.radioID else { return }
      let scopedChannelID = channelRadioID == self.radioID ? channelID : nil
      let previous = activeConversationSyncTask
      previous?.cancel()
      activeConversationSyncTask = Task { [host = self.host] in
        await previous?.value
        guard !Task.isCancelled else { return }
        try? await host.dispatch(
          .setActiveConversation(
            contactId: contactID?.ffiBytes,
            channelId: scopedChannelID.map(ChannelId.init)
          )
        )
      }
    }
  }

  // MARK: - Event Monitoring

  public func startEventMonitoring(radioID: UUID) async {
    guard isAcceptingRuntimeWork else { return }
    if let eventMonitoringStartTask {
      await eventMonitoringStartTask.value
      return
    }
    guard eventMonitoringState == .stopped else { return }
    eventMonitoringState = .starting
    let worker = Task {
      await performEventMonitoringStart(radioID: radioID)
    }
    eventMonitoringStartTask = worker
    await worker.value
    eventMonitoringStartTask = nil
  }

  private func performEventMonitoringStart(radioID: UUID) async {
    guard eventMonitoringState == .starting, isAcceptingRuntimeWork else { return }
    await advertisementService.startEventMonitoring(radioID: radioID)
    guard eventMonitoringState == .starting, isAcceptingRuntimeWork else { return }
    rxLogService.startEventMonitoring(radioID: radioID)
    guard eventMonitoringState == .starting, isAcceptingRuntimeWork else { return }

    Task {
      try? await dataStore.pruneDebugLogEntries(
        olderThan: Date().addingTimeInterval(-DebugLogRetention.window),
        keepCount: DebugLogRetention.maxEntries
      )
    }

    Task {
      if let cutoff = Calendar.current.date(
        byAdding: .year,
        value: Self.snapshotRetentionYears,
        to: .now
      ) {
        try? await dataStore.deleteOldNodeStatusSnapshots(olderThan: cutoff)
      }
    }

    eventMonitoringState = .active
  }

  public func stopEventMonitoring() async {
    if let eventMonitoringStopTask {
      await eventMonitoringStopTask.value
      return
    }
    guard eventMonitoringState == .active || eventMonitoringState == .starting else { return }
    eventMonitoringState = .stopping
    let starting = eventMonitoringStartTask
    let worker = Task {
      await starting?.value
      await performEventMonitoringStop()
    }
    eventMonitoringStopTask = worker
    await worker.value
    eventMonitoringStopTask = nil
  }

  private func performEventMonitoringStop() async {
    await advertisementService.stopEventMonitoring()
    rxLogService.stopEventMonitoring()
    await remoteNodeService.stopEventMonitoring()
    await debugLogBuffer.shutdown()
    eventMonitoringState = .stopped
  }

  public func tearDown() async {
    cancellationToken.cancel()
    if let tearDownTask {
      await tearDownTask.value
      return
    }
    let worker = Task { await performTearDown() }
    tearDownTask = worker
    await worker.value
  }

  private func performTearDown() async {
    let router = pushRouterTask
    pushRouterTask = nil
    router?.cancel()
    await router?.value
    discoverHub.close()

    settingsService.closeEvents()
    roomServerService.closeEvents()
    messageService.closeEventStreams()
    await contactService.stopEventMonitoring()
    await channelService.stopEventMonitoring()
    await deviceService.stopMonitoring()
    heardRepeatsService.stopEventMonitoring()
    await stopEventMonitoring()
    await advertisementService.stopEventMonitoring()
    await syncCoordinator.retire()

    notificationService.onActiveConversationChanged = nil
    activeConversationSyncTask?.cancel()
    activeConversationSyncTask = nil
    notificationService.isSuppressingNotifications = false
    notificationService.cancelPendingBadgeUpdate()
    notificationService.getBadgeCount = nil
  }

  // MARK: - Session Operations

  public func getStatsRadio() async throws -> RadioStats {
    try await settingsService.getStatsRadio()
  }

  public func sendTrace(
    tag: UInt32? = nil,
    authCode: UInt32 = 0,
    hashWidth: TraceHashWidth = .oneByte,
    path: Data = Data()
  ) async throws -> MessageSentInfo {
    try await binaryProtocolService.sendTrace(
      tag: tag,
      authCode: authCode,
      hashWidth: hashWidth,
      path: path
    )
  }

  public func executeTrace(
    tag: UInt32? = nil,
    authCode: UInt32 = 0,
    hashWidth: TraceHashWidth = .oneByte,
    path: Data = Data(),
    mode: TraceExecutionMode
  ) async throws -> TraceExecutionResult {
    try await binaryProtocolService.executeTrace(
      tag: tag,
      authCode: authCode,
      hashWidth: hashWidth,
      path: path,
      mode: mode
    )
  }

  public func sendNodeDiscoverRequest(
    filter: UInt8,
    prefixOnly: Bool = false,
    tag: UInt32
  ) async throws -> UInt32 {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw MeshCoreError.notConnected
    }
    do {
      return try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.sendNodeDiscoverRequest(
          filter: filter,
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

  public func discoverResponses() async -> AsyncStream<DiscoverResponse> {
    guard isAcceptingRuntimeWork else {
      return AsyncStream { $0.finish() }
    }
    return discoverHub.makeStream()
  }

  public func rxPacketPulses() -> AsyncStream<RxPacketPulse> {
    rxLogService.pulseStream()
  }

  public func discoverRegions(
    radioID: UUID,
    knownRegions: [String]
  ) async -> RegionDiscoveryService.Outcome {
    guard isAcceptingRuntimeWork, host.connectionState.radioIDOrNil == radioID else {
      return .sendFailed
    }
    let tag = host.nextTraceTag()
    do {
      let outcome = try await host.runCancellableAsyncOp { runtime, clock, cancel in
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

  // MARK: - Central PushEvent Router

  private struct PushRouterTargets: Sendable {
    let connectionGeneration: UInt64
    let discoverHub: StreamBroadcastHub<DiscoverResponse>
    let syncCoordinator: SyncCoordinator
    let advertisementService: AdvertisementService
    let contactService: ContactService
    let channelService: ChannelService
    let messageService: MessageService
    let rxLogService: RxLogService
    let heardRepeatsService: HeardRepeatsService
    let remoteNodeService: RemoteNodeService
    let roomServerService: RoomServerService
  }

  private nonisolated static func startPushEventRouter(
    pushStream: AsyncStream<PushEvent>,
    targets: PushRouterTargets
  ) -> Task<Void, Never> {
    Task.detached {
      for await event in pushStream {
        guard !Task.isCancelled else { break }
        await routePushEvent(event, targets: targets)
      }
    }
  }

  private nonisolated static func routePushEvent(
    _ event: PushEvent,
    targets: PushRouterTargets
  ) async {
    switch event {
    case let .connectionStateChanged(state):
      if case let .disconnected(gen) = state,
         targets.connectionGeneration == 0 || gen == nil || gen == targets.connectionGeneration {
        targets.discoverHub.close()
      }

    case let .meshDiscoverResponse(ffiResponse):
      targets.discoverHub.publish(DiscoverResponse(ffi: ffiResponse))

    case let .channelSlotOccupantsChanged(eventRadioID, changedSlots):
      if !changedSlots.isEmpty {
        await targets.channelService.handleSlotOccupantsChanged(
          radioID: eventRadioID.uuid,
          slots: Set(changedSlots)
        )
      }
      await targets.syncCoordinator.handlePushEvent(event)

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
      await targets.syncCoordinator.handlePushEvent(event)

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
      await targets.syncCoordinator.handlePushEvent(event)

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
      await targets.syncCoordinator.handlePushEvent(event)

    case .inboundMessageCommitted, .roomMessageCommitted, .syncActivityEnded, .syncCompleted:
      await targets.syncCoordinator.handlePushEvent(event)

    case let .roomMembershipUpdated(rawRoomMembershipID, isConnected, _):
      targets.remoteNodeService.publishSessionState(rawSessionID: rawRoomMembershipID, isConnected: isConnected)
      await targets.syncCoordinator.handlePushEvent(event)

    case let .remoteAdminTargetUpdated(rawTargetID, isConnected, _):
      targets.remoteNodeService.publishSessionState(rawSessionID: rawTargetID, isConnected: isConnected)
      await targets.syncCoordinator.handlePushEvent(event)

    case let .roomMembershipRemoved(rawRoomMembershipID):
      targets.remoteNodeService.publishSessionState(rawSessionID: rawRoomMembershipID, isConnected: false)
      await targets.syncCoordinator.handlePushEvent(event)

    case let .remoteAdminTargetRemoved(rawTargetID):
      targets.remoteNodeService.publishSessionState(rawSessionID: rawTargetID, isConnected: false)
      await targets.syncCoordinator.handlePushEvent(event)

    case let .roomMessageStatusUpdated(rawRoomMembershipID, rawMessageID, status):
      _ = rawRoomMembershipID
      targets.roomServerService.publishMessageStatus(rawMessageID: rawMessageID, status: status)

    case let .roomConnectionRecovered(rawRoomMembershipID):
      targets.roomServerService.publishConnectionRecovered(rawSessionID: rawRoomMembershipID)

    case let .contactsDeleted(_, _, clearStorageFull):
      if clearStorageFull {
        targets.contactService.publishNodeDeleted()
      }
      await targets.advertisementService.handlePushEvent(event)
      await targets.syncCoordinator.handlePushEvent(event)

    case .contactAdvertisementApplied, .nodeStorageFullChanged:
      await targets.advertisementService.handlePushEvent(event)

    case .newContactDiscovered, .orphanDirectMessagesAdopted:
      await targets.advertisementService.handlePushEvent(event)
      await targets.syncCoordinator.handlePushEvent(event)

    case .inboundCliResponse, .radioWiFiChanged,
         .identityImportSucceeded, .identityImportFailed,
         .syncActivityStarted, .syncExhausted, .radioEraseDeferred,
         .watchlistRefreshStarted, .watchlistPhaseChanged, .watchlistTargetCompleted,
         .watchlistFailuresUpdated, .watchlistRefreshFinished,
         .meshBattery, .meshTraceData, .traceSnrObserved, .rxLogEntryRecorded:
      break
    }
  }
}

// MARK: - Factory Methods

#if DEBUG
  public extension ServiceContainer {
    static func forTesting(
      host: RustRuntimeHost,
      radioID: UUID = UUID(),
      connectionGeneration: UInt64 = 0,
      dataStore: PersistenceStore? = nil,
      notificationService: NotificationService? = nil
    ) -> ServiceContainer {
      ServiceContainer(
        host: host,
        dataStore: dataStore,
        radioID: radioID,
        connectionGeneration: connectionGeneration,
        notificationService: notificationService,
        assignSharedDebugLogBuffer: false
      )
    }
  }
#endif
