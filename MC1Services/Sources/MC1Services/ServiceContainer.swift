import Foundation
internal import MC1FFIBindings
import Synchronization

/// Lightweight per-snapshot `(radioID, connectionGeneration)` projection forwarding to
/// `RustRuntimeHost`'s process-lifetime domain clients with zero host teardown.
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

  private var eventMonitoringState: EventMonitoringState = .stopped
  private var eventMonitoringStartTask: Task<Void, Never>?
  private var eventMonitoringStopTask: Task<Void, Never>?
  private var tearDownTask: Task<Void, Never>?
  private var activeConversationSyncTask: Task<Void, Never>?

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
    let resolvedStore = dataStore ?? host.dataStore

    self.host = host
    self.radioID = radioID
    self.connectionGeneration = connectionGeneration
    self.dataStore = resolvedStore
    inlineImageDimensionsStore = host.inlineImageDimensionsStore

    let resolvedNotificationService = suppliedNotificationService ?? NotificationService()
    notificationService = resolvedNotificationService
    let resolvedSyncCoordinator = SyncCoordinator(
      host: host,
      dataStore: resolvedStore,
      radioID: radioID,
      notificationService: resolvedNotificationService,
      cancellationToken: cancellationToken,
      autoMonitorPushEvents: true
    )
    resolvedNotificationService.isSuppressingNotifications = resolvedSyncCoordinator.initialSyncStage != .idle
    syncCoordinator = resolvedSyncCoordinator

    heardRepeatsService = HeardRepeatsService(
      sharedEventHub: host.heardRepeatsService.eventHub,
      cancellationToken: cancellationToken
    )
    rxLogService = RxLogService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore,
      sharedRegionUpdateHub: host.rxLogService.regionUpdateHub,
      cancellationToken: cancellationToken
    )
    let resolvedRemoteNodeService = RemoteNodeService(
      host: host,
      dataStore: resolvedStore,
      sharedEventHub: host.remoteNodeService.eventHub,
      sharedKeepAliveBox: host.remoteNodeService.keepAliveBox,
      cancellationToken: cancellationToken
    )
    remoteNodeService = resolvedRemoteNodeService
    contactService = ContactService(
      host: host,
      dataStore: resolvedStore,
      syncCoordinator: resolvedSyncCoordinator,
      sharedEventHub: host.contactService.eventHub,
      cancellationToken: cancellationToken
    )
    let resolvedMessageService = MessageService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore,
      sharedStatusEventHub: host.messageService.statusEventHub,
      cancellationToken: cancellationToken
    )
    messageService = resolvedMessageService
    channelService = ChannelService(
      host: host,
      dataStore: resolvedStore,
      sharedSlotHandlerBox: host.channelService.slotHandlerBox,
      sharedSlotOccupantHub: host.channelService.slotOccupantHub
    )
    settingsService = SettingsService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore,
      cancellationToken: cancellationToken,
      sharedEventHub: host.settingsService.eventHub
    )
    deviceService = DeviceService(dataStore: resolvedStore, radioID: radioID)
    advertisementService = AdvertisementService(
      host: host,
      radioID: radioID,
      dataStore: resolvedStore,
      notificationService: resolvedNotificationService,
      sharedEventHub: host.advertisementService.eventHub,
      sharedNotificationRegistry: host.advertisementService.notificationRegistry,
      cancellationToken: cancellationToken
    )
    binaryProtocolService = BinaryProtocolService(host: host, radioID: radioID)
    let resolvedDebugLogBuffer = host.debugLogBuffer
    debugLogBuffer = resolvedDebugLogBuffer
    if assignSharedDebugLogBuffer {
      DebugLogBuffer.shared = resolvedDebugLogBuffer
    }
    nodeConfigService = NodeConfigService(host: host, cancellationToken: cancellationToken)

    repeaterAdminService = RemoteAdminService(
      host: host,
      remoteNodeService: resolvedRemoteNodeService,
      dataStore: resolvedStore,
      radioID: radioID,
      role: .repeater
    )
    roomAdminService = RemoteAdminService(
      host: host,
      remoteNodeService: resolvedRemoteNodeService,
      dataStore: resolvedStore,
      radioID: radioID,
      role: .roomServer
    )
    roomServerService = RoomServerService(
      host: host,
      dataStore: resolvedStore,
      radioID: radioID,
      sharedEventHub: host.roomServerService.eventHub,
      cancellationToken: cancellationToken
    )

    notificationActionHandler = NotificationActionHandler(
      dataStore: resolvedStore,
      messageService: resolvedMessageService,
      notificationService: resolvedNotificationService,
      syncCoordinator: resolvedSyncCoordinator
    )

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
    await channelService.stopEventMonitoring()
    await deviceService.stopMonitoring()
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
    guard isAcceptingRuntimeWork else {
      throw MeshCoreError.notConnected
    }
    return try await host.sendNodeDiscoverRequest(
      radioID: radioID,
      filter: filter,
      prefixOnly: prefixOnly,
      tag: tag
    )
  }

  public func discoverResponses() async -> AsyncStream<DiscoverResponse> {
    guard isAcceptingRuntimeWork else {
      return AsyncStream { $0.finish() }
    }
    return host.discoverResponses(scopedTo: cancellationToken)
  }

  public func rxPacketPulses() -> AsyncStream<RxPacketPulse> {
    rxLogService.pulseStream()
  }

  public func discoverRegions(
    radioID: UUID,
    knownRegions: [String]
  ) async -> RegionDiscoveryService.Outcome {
    guard isAcceptingRuntimeWork else {
      return .sendFailed
    }
    return await host.discoverRegions(radioID: radioID, knownRegions: knownRegions)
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
