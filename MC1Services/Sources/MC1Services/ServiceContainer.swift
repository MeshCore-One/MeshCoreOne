import Foundation
internal import MC1FFIBindings
import Synchronization

public final class ServiceLifetime: Sendable {
  private let active = Mutex(true)

  public init() {}

  public var isActive: Bool {
    active.withLock { $0 }
  }

  public func retire() {
    active.withLock { $0 = false }
  }

  public func checkActive() throws {
    guard isActive else { throw CancellationError() }
  }
}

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
  let receiveLifetime = ReceiveScope.Lifetime()
  let serviceLifetime = ServiceLifetime()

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
  public let reactionService: ReactionService
  public let nodeConfigService: NodeConfigService
  public let nodeSnapshotService: NodeSnapshotService

  // MARK: - Remote Node Services

  public let remoteNodeService: RemoteNodeService
  public let repeaterAdminService: RepeaterAdminService
  public let roomAdminService: RoomAdminService
  public let roomServerService: RoomServerService

  // MARK: - Sync Coordination

  public let syncCoordinator: SyncCoordinator

  // MARK: - Chat Send Queue

  public let chatSendQueueService: ChatSendQueueService

  // MARK: - Notification Actions

  public let notificationActionHandler: NotificationActionHandler

  // MARK: - State

  private enum EventMonitoringState {
    case stopped
    case starting
    case active
    case stopping
  }

  private var eventMonitoringState: EventMonitoringState = .stopped
  private var eventMonitoringStartTask: Task<Void, Never>?
  private var eventMonitoringStopTask: Task<Void, Never>?
  private var tearDownTask: Task<Void, Never>?
  private var activeConversationSyncTask: Task<Void, Never>?
  private var pushRouterTask: Task<Void, Never>?
  private let discoverHub = StreamBroadcastHub<DiscoverResponse>(bufferingPolicy: .unbounded)
  private var isTornDown = false

  public var isAcceptingRuntimeWork: Bool {
    !isTornDown && !host.isClosed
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
    let (initialStage, pushStream) = host.pushEventsWithSyncStage(for: radioID)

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
      containerLifetime: receiveLifetime,
      initialSyncStage: initialStage,
      autoMonitorPushEvents: false
    )
    resolvedNotificationService.isSuppressingNotifications = resolvedSyncCoordinator.initialSyncStage != .idle
    syncCoordinator = resolvedSyncCoordinator

    let resolvedHeardRepeatsService = HeardRepeatsService(
      host: host,
      dataStore: resolvedStore
    )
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
      dataStore: resolvedStore
    )
    messageService = resolvedMessageService
    let resolvedChannelService = ChannelService(
      host: host,
      dataStore: resolvedStore
    )
    channelService = resolvedChannelService
    settingsService = SettingsService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore,
      lifetime: serviceLifetime
    )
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
    reactionService = ReactionService(dataStore: resolvedStore)
    nodeConfigService = NodeConfigService(host: host, lifetime: serviceLifetime)
    nodeSnapshotService = NodeSnapshotService(dataStore: resolvedStore)

    let resolvedRepeaterAdminService = RepeaterAdminService(
      host: host,
      remoteNodeService: resolvedRemoteNodeService,
      dataStore: resolvedStore,
      radioID: radioID
    )
    repeaterAdminService = resolvedRepeaterAdminService
    let resolvedRoomAdminService = RoomAdminService(
      host: host,
      remoteNodeService: resolvedRemoteNodeService,
      dataStore: resolvedStore,
      radioID: radioID
    )
    roomAdminService = resolvedRoomAdminService
    let resolvedRoomServerService = RoomServerService(
      host: host,
      dataStore: resolvedStore,
      radioID: radioID
    )
    roomServerService = resolvedRoomServerService

    chatSendQueueService = ChatSendQueueService(
      radioID: radioID,
      host: host,
      dataStore: resolvedStore
    )
    notificationActionHandler = NotificationActionHandler(
      dataStore: resolvedStore,
      messageService: resolvedMessageService,
      notificationService: resolvedNotificationService,
      roomServerService: resolvedRoomServerService,
      syncCoordinator: resolvedSyncCoordinator
    )

    let routerTargets = PushRouterTargets(
      radioID: radioID,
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
      repeaterAdminService: resolvedRepeaterAdminService,
      roomAdminService: resolvedRoomAdminService,
      roomServerService: resolvedRoomServerService
    )
    pushRouterTask = Self.startPushEventRouter(pushStream: pushStream, targets: routerTargets)

    resolvedNotificationService.onActiveConversationChanged = { [weak self] contactID, channelIndex, channelRadioID in
      guard let self, isAcceptingRuntimeWork, host.connectionState.radioIDOrNil == self.radioID else { return }
      let scopedChannelIndex = channelRadioID == self.radioID ? channelIndex : nil
      let previous = activeConversationSyncTask
      previous?.cancel()
      activeConversationSyncTask = Task { [host = self.host] in
        await previous?.value
        guard !Task.isCancelled else { return }
        try? await host.dispatch(
          .setActiveConversation(
            contactId: contactID?.ffiBytes,
            channelIndex: scopedChannelIndex
          )
        )
      }
    }
  }

  // MARK: - Event Monitoring

  public func startEventMonitoring(radioID: UUID) async {
    guard !isTornDown, !host.isClosed else { return }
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
    guard eventMonitoringState == .starting, !isTornDown, !host.isClosed else { return }
    await advertisementService.startEventMonitoring(radioID: radioID)
    guard eventMonitoringState == .starting, !isTornDown, !host.isClosed else { return }
    await rxLogService.startEventMonitoring(radioID: radioID)
    guard eventMonitoringState == .starting, !isTornDown, !host.isClosed else { return }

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
        await nodeSnapshotService.pruneOldSnapshots(olderThan: cutoff)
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
    await rxLogService.stopEventMonitoring()
    await remoteNodeService.stopEventMonitoring()
    await debugLogBuffer.shutdown()
    eventMonitoringState = .stopped
  }

  public func tearDown() async {
    receiveLifetime.retire()
    serviceLifetime.retire()
    isTornDown = true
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
    await repeaterAdminService.stopEventMonitoring()
    await roomAdminService.stopEventMonitoring()
    await contactService.stopEventMonitoring()
    await channelService.stopEventMonitoring()
    await deviceService.stopMonitoring()
    await heardRepeatsService.stopEventMonitoring()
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
    tag: UInt32,
    authCode: UInt32 = 0,
    flags: UInt8,
    path: Data
  ) async throws -> MessageSentInfo {
    guard host.connectionState.radioIDOrNil == radioID else {
      throw MeshCoreError.notConnected
    }
    do {
      let sent = try await host.runCancellableAsyncOp { runtime, clock, cancel in
        try await runtime.sendTrace(
          tag: tag,
          authCode: authCode,
          flags: flags,
          path: path,
          clock: clock,
          cancel: cancel
        )
      }
      return MessageSentInfo(ffi: sent)
    } catch {
      throw RustErrorBridge.mapMeshCoreError(error)
    }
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
    let radioID: UUID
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
    let repeaterAdminService: RepeaterAdminService
    let roomAdminService: RoomAdminService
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
      await targets.syncCoordinator.handlePushEvent(event)

    case let .meshDiscoverResponse(ffiResponse):
      targets.discoverHub.publish(DiscoverResponse(ffi: ffiResponse))

    case let .channelSlotOccupantsChanged(rawRadioID, changedSlots):
      if let eventRadioID = UUID(ffiBytes: rawRadioID), !changedSlots.isEmpty {
        await targets.channelService.handleSlotOccupantsChanged(
          radioID: eventRadioID,
          slots: Set(changedSlots)
        )
      }
      await targets.syncCoordinator.handlePushEvent(event)

    case let .messagesRegionUpdated(rawIDs):
      targets.rxLogService.publishRegionUpdates(rawIDs: rawIDs)

    case let .heardRepeatRecorded(rawMessageID, count):
      targets.heardRepeatsService.publish(rawMessageID: rawMessageID, count: count)

    case let .messageStatusResolved(rawID, rawStatus, roundTripTime, timestampUpdated):
      targets.messageService.publishStatusResolved(
        rawID: rawID,
        rawStatus: rawStatus,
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

    case .inboundMessageCommitted, .roomMessageCommitted,
         .syncActivityStarted, .syncActivityEnded, .syncCompleted, .syncExhausted, .radioEraseDeferred:
      await targets.syncCoordinator.handlePushEvent(event)

    case let .inboundCliResponse(rawRadioID, senderPrefix, text):
      guard UUID(ffiBytes: rawRadioID) == targets.radioID else { return }
      await targets.repeaterAdminService.handleInboundCLI(senderPrefix: senderPrefix, text: text)
      await targets.roomAdminService.handleInboundCLI(senderPrefix: senderPrefix, text: text)

    case let .remoteSessionUpdated(rawSessionID, isConnected, _):
      targets.remoteNodeService.publishSessionState(rawSessionID: rawSessionID, isConnected: isConnected)
      await targets.syncCoordinator.handlePushEvent(event)

    case let .remoteSessionRemoved(rawSessionID):
      targets.remoteNodeService.publishSessionState(rawSessionID: rawSessionID, isConnected: false)
      await targets.syncCoordinator.handlePushEvent(event)

    case let .roomMessageStatusUpdated(_, rawMessageID, rawStatus):
      targets.roomServerService.publishMessageStatus(rawMessageID: rawMessageID, rawStatus: rawStatus)

    case let .roomConnectionRecovered(rawSessionID):
      targets.roomServerService.publishConnectionRecovered(rawSessionID: rawSessionID)

    case let .contactsDeleted(_, _, clearStorageFull):
      if clearStorageFull {
        targets.contactService.publishNodeDeleted()
      }
      await targets.advertisementService.handlePushEvent(event)
      await targets.syncCoordinator.handlePushEvent(event)

    case .contactAdvertisementApplied, .nodeStorageFullChanged, .meshTraceData, .traceSnrObserved:
      await targets.advertisementService.handlePushEvent(event)

    case .newContactDiscovered, .orphanDirectMessagesAdopted:
      await targets.advertisementService.handlePushEvent(event)
      await targets.syncCoordinator.handlePushEvent(event)

    case .identityImportSucceeded, .identityImportFailed,
         .watchlistRefreshStarted, .watchlistPhaseChanged, .watchlistTargetCompleted,
         .watchlistFailuresUpdated, .watchlistRefreshFinished,
         .radioWiFiChanged, .meshBattery,
         .advertContactSyncCompleted, .contactsChanged, .dirtyScopes, .rxLogEntryRecorded:
      break
    }
  }
}

// MARK: - Factory Methods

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
