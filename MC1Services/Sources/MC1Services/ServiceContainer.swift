import Foundation
internal import MC1FFIBindings

/// Owns the service graph for one connection; retirement joins `tearDown()` before replacement.
/// `ConnectionManager` injects its process-lifetime `RustDataStore` so reconnects share one store.
@Observable
@MainActor
public final class ServiceContainer {
  private static let snapshotRetentionYears = -1

  // MARK: - Core Infrastructure

  public let host: RustRuntimeHost
  public let facades: RustServiceFacades
  public let radioID: UUID
  public let connectionGeneration: UInt64

  public let dataStore: PersistenceStore
  let receiveLifetime = ReceiveScope.Lifetime()
  private let operationGate: RadioOperationGate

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
  private var activeDiscoverTasks: [UUID: Task<Void, Never>] = [:]
  private var isTornDown = false

  public var isAcceptingRuntimeWork: Bool {
    !isTornDown && !host.isClosed
  }

  var isEventMonitoringActive: Bool {
    eventMonitoringState == .starting || eventMonitoringState == .active
  }

  // MARK: - Initialization

  public convenience init(
    host: RustRuntimeHost,
    dataStore: PersistenceStore? = nil,
    radioID: UUID,
    connectionGeneration: UInt64 = 0,
    radioWiFiState: RadioWiFiState? = nil,
    notificationService suppliedNotificationService: NotificationService? = nil,
    assignSharedDebugLogBuffer: Bool = true
  ) {
    self.init(
      host: host,
      dataStore: dataStore,
      radioID: radioID,
      connectionGeneration: connectionGeneration,
      radioWiFiState: radioWiFiState,
      radioCLICorrelationScope: nil,
      notificationService: suppliedNotificationService,
      assignSharedDebugLogBuffer: assignSharedDebugLogBuffer
    )
  }

  init(
    host: RustRuntimeHost,
    dataStore: PersistenceStore? = nil,
    radioID: UUID,
    connectionGeneration: UInt64 = 0,
    radioWiFiState: RadioWiFiState? = nil,
    radioCLICorrelationScope: RadioCLIPrefixScope?,
    notificationService suppliedNotificationService: NotificationService? = nil,
    assignSharedDebugLogBuffer: Bool = true
  ) {
    let resolvedStore = dataStore ?? RustDataStore(host: host)
    let resolvedFacades = RustServiceFacades(host: host, dataStore: resolvedStore)
    let containerGate = RadioOperationGate(
      host: host,
      boundRadioID: radioID,
      expectedGeneration: connectionGeneration,
      containerLifetime: receiveLifetime
    )

    self.host = host
    facades = resolvedFacades
    self.radioID = radioID
    self.connectionGeneration = connectionGeneration
    self.dataStore = resolvedStore
    operationGate = containerGate
    inlineImageDimensionsStore = InlineImageDimensionsStore()

    let resolvedNotificationService = suppliedNotificationService ?? NotificationService()
    notificationService = resolvedNotificationService
    let resolvedSyncCoordinator = SyncCoordinator(
      host: host,
      dataStore: resolvedStore,
      radioID: radioID,
      notificationService: resolvedNotificationService,
      containerLifetime: receiveLifetime
    )
    resolvedNotificationService.isSuppressingNotifications = resolvedSyncCoordinator.initialSyncStage != .idle
    syncCoordinator = resolvedSyncCoordinator

    heardRepeatsService = HeardRepeatsService(
      host: host,
      dataStore: resolvedStore
    )
    rxLogService = RxLogService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore,
      rxLogFacade: resolvedFacades.rxLogFacade
    )
    let resolvedRemoteNodeService = RemoteNodeService(
      host: host,
      dataStore: resolvedStore,
      remoteNodeFacade: resolvedFacades.remoteNodeFacade,
      messageFacade: resolvedFacades.messageFacade,
      operationGate: containerGate
    )
    remoteNodeService = resolvedRemoteNodeService
    contactService = ContactService(
      host: host,
      dataStore: resolvedStore,
      contactFacade: resolvedFacades.contactFacade,
      settingsFacade: resolvedFacades.settingsFacade,
      syncCoordinator: resolvedSyncCoordinator,
      operationGate: containerGate
    )
    let resolvedMessageService = MessageService(
      host: host,
      dataStore: resolvedStore,
      messageFacade: resolvedFacades.messageFacade,
      operationGate: containerGate
    )
    messageService = resolvedMessageService
    channelService = ChannelService(
      host: host,
      dataStore: resolvedStore,
      channelFacade: resolvedFacades.channelFacade,
      operationGate: containerGate
    )
    settingsService = SettingsService(
      host: host,
      radioID: radioID,
      radioWiFiState: radioWiFiState ?? RadioWiFiState(radioID: radioID),
      radioCLICorrelationScope: radioCLICorrelationScope,
      dataStore: resolvedStore,
      settingsFacade: resolvedFacades.settingsFacade,
      operationGate: containerGate
    )
    deviceService = DeviceService(dataStore: resolvedStore, radioID: radioID)
    advertisementService = AdvertisementService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore,
      settingsFacade: resolvedFacades.settingsFacade,
      notificationService: resolvedNotificationService,
      operationGate: containerGate
    )
    binaryProtocolService = BinaryProtocolService(
      host: host,
      settingsFacade: resolvedFacades.settingsFacade,
      remoteNodeFacade: resolvedFacades.remoteNodeFacade,
      operationGate: containerGate
    )
    let resolvedDebugLogBuffer = DebugLogBuffer(dataStore: resolvedStore)
    debugLogBuffer = resolvedDebugLogBuffer
    if assignSharedDebugLogBuffer {
      DebugLogBuffer.shared = resolvedDebugLogBuffer
    }
    reactionService = ReactionService(
      dataStore: resolvedStore,
      messageFacade: resolvedFacades.messageFacade
    )
    nodeConfigService = NodeConfigService(
      host: host,
      nodeConfigFacade: resolvedFacades.nodeConfigFacade,
      operationGate: containerGate
    )
    nodeSnapshotService = NodeSnapshotService(dataStore: resolvedStore)

    repeaterAdminService = RepeaterAdminService(
      host: host,
      remoteNodeService: resolvedRemoteNodeService,
      dataStore: resolvedStore,
      remoteNodeFacade: resolvedFacades.remoteNodeFacade,
      radioID: radioID,
      operationGate: containerGate
    )
    roomAdminService = RoomAdminService(
      host: host,
      remoteNodeService: resolvedRemoteNodeService,
      dataStore: resolvedStore,
      radioID: radioID,
      operationGate: containerGate
    )
    let resolvedRoomServerService = RoomServerService(
      host: host,
      dataStore: resolvedStore,
      roomServerFacade: resolvedFacades.roomServerFacade,
      radioID: radioID,
      operationGate: containerGate
    )
    roomServerService = resolvedRoomServerService

    chatSendQueueService = ChatSendQueueService(
      radioID: radioID,
      host: host,
      dataStore: resolvedStore,
      messageFacade: resolvedFacades.messageFacade,
      operationGate: containerGate
    )
    notificationActionHandler = NotificationActionHandler(
      dataStore: resolvedStore,
      messageService: resolvedMessageService,
      notificationService: resolvedNotificationService,
      roomServerService: resolvedRoomServerService,
      syncCoordinator: resolvedSyncCoordinator
    )

    resolvedNotificationService.onActiveConversationChanged = { [weak self] contactID, channelIndex, channelRadioID in
      guard let self, operationGate.isActive(for: self.radioID) else { return }
      let scopedChannelIndex = channelRadioID == self.radioID ? channelIndex : nil
      let previous = activeConversationSyncTask
      previous?.cancel()
      activeConversationSyncTask = Task { [facades = self.facades] in
        await previous?.value
        guard !Task.isCancelled else { return }
        try? await facades.messageFacade.setActiveConversation(
          contactID: contactID,
          channelIndex: scopedChannelIndex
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
    for task in activeDiscoverTasks.values {
      task.cancel()
    }
    activeDiscoverTasks.removeAll()

    chatSendQueueService.beginRetirement()
    await nodeConfigService.retire()
    await settingsService.retireRadioWiFiOperations()
    await settingsService.retire()
    await roomServerService.retire()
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

    await chatSendQueueService.shutdown()
  }

  // MARK: - Session Operations

  public func getStatsRadio() async throws -> RadioStats {
    try operationGate.requireActive(radioID: radioID, throwing: SettingsServiceError.notConnected)
    return try await facades.settingsFacade.getStatsRadio()
  }

  public func sendTrace(
    tag: UInt32,
    authCode: UInt32 = 0,
    flags: UInt8,
    path: Data
  ) async throws -> MessageSentInfo {
    try operationGate.requireActive(radioID: radioID, throwing: MeshCoreError.notConnected)
    return try await facades.settingsFacade.sendTrace(
      tag: tag,
      authCode: authCode,
      flags: flags,
      path: path
    )
  }

  public func sendNodeDiscoverRequest(
    filter: UInt8,
    prefixOnly: Bool = false,
    tag: UInt32
  ) async throws -> UInt32 {
    try operationGate.requireActive(radioID: radioID, throwing: MeshCoreError.notConnected)
    return try await facades.settingsFacade.sendNodeDiscoverRequest(
      filter: filter,
      prefixOnly: prefixOnly,
      tag: tag
    )
  }

  public func discoverResponses() async -> AsyncStream<DiscoverResponse> {
    guard isAcceptingRuntimeWork else {
      return AsyncStream { $0.finish() }
    }
    let pushStream = host.pushEvents()
    let expectedGen = connectionGeneration
    let streamID = UUID()
    return AsyncStream { continuation in
      let task = Task { @MainActor [weak self] in
        for await event in pushStream {
          guard !Task.isCancelled else { break }
          switch event {
          case let .meshDiscoverResponse(ffiResponse):
            continuation.yield(DiscoverResponse(ffi: ffiResponse))
          case let .connectionStateChanged(.disconnected(gen))
            where expectedGen == 0 || gen == nil || gen == expectedGen:
            self?.activeDiscoverTasks.removeValue(forKey: streamID)
            continuation.finish()
            return
          default:
            continue
          }
        }
        self?.activeDiscoverTasks.removeValue(forKey: streamID)
        continuation.finish()
      }
      activeDiscoverTasks[streamID] = task
      continuation.onTermination = { [weak self] _ in
        Task { @MainActor in
          self?.activeDiscoverTasks.removeValue(forKey: streamID)?.cancel()
        }
      }
    }
  }

  public func discoverRegions(
    radioID: UUID,
    knownRegions: [String]
  ) async -> RegionDiscoveryService.Outcome {
    guard operationGate.isActive(for: radioID) else {
      return .sendFailed
    }
    return await facades.settingsFacade.discoverRegions(knownRegions: knownRegions)
  }
}

// MARK: - Factory Methods

public extension ServiceContainer {
  static func forTesting(
    host: RustRuntimeHost,
    radioID: UUID = UUID(),
    connectionGeneration: UInt64 = 0,
    dataStore: PersistenceStore? = nil,
    radioWiFiState: RadioWiFiState? = nil,
    notificationService: NotificationService? = nil
  ) -> ServiceContainer {
    ServiceContainer(
      host: host,
      dataStore: dataStore,
      radioID: radioID,
      connectionGeneration: connectionGeneration,
      radioWiFiState: radioWiFiState,
      notificationService: notificationService,
      assignSharedDebugLogBuffer: false
    )
  }
}
